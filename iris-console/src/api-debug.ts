import { nextTick, onUnmounted, reactive, ref, type Ref } from "vue";

export interface DebugExchange {
  method: string;
  path: string;
  headers: Record<string, string>;
  body?: unknown;
  status?: number;
  response?: unknown;
  location?: string;
  milliseconds?: number;
  error?: string;
}

export interface DebugRound {
  id: string;
  body: Record<string, any>;
  idem: string;
  prefer: string;
  asynchronous: boolean;
  calls: DebugExchange[];
  omitted: number;
  state?: Record<string, any>;
  displayed?: boolean;
  claimed: Record<string, unknown>;
}

/** Public API calls never use the Console cookie. Credentials only live in this page instance. */
export function useApiDebug(apiKey: Ref<string>, autoReceipt: Ref<boolean>) {
  const rounds = ref<DebugRound[]>([]);
  const active = ref<DebugRound>();
  const busy = ref(false);
  const error = ref("");
  const secrets = new Map<
    string,
    {
      key: string;
      claims: Map<string, string>;
      callbacks: Map<string, { json: string; idem: string }>;
    }
  >();
  let controller: AbortController | undefined;
  let disposed = false;
  const pending = (round: DebugRound) =>
    ["queued", "running"].includes(round.state?.status);

  function safe(value: any, key: string): any {
    if (typeof value === "string")
      return key ? value.replaceAll(key, "[已隐藏]") : value;
    if (Array.isArray(value)) return value.map((v) => safe(v, key));
    if (value && typeof value === "object")
      return Object.fromEntries(
        Object.entries(value).map(([name, v]) => [
          name,
          [
            "authorization",
            "execution_token",
            "api_key",
            "access_token",
          ].includes(name.toLowerCase())
            ? "[已隐藏]"
            : safe(v, key),
        ]),
      );
    return value;
  }

  async function call(
    round: DebugRound,
    path: string,
    method = "GET",
    body?: unknown,
    idem?: string,
    prefer?: string,
    signal?: AbortSignal,
    approvalKey?: string,
  ) {
    const credential = approvalKey
      ? { key: approvalKey }
      : secrets.get(round.id)!;
    const headers: Record<string, string> = {
      Authorization: "Bearer " + credential.key,
    };
    if (body !== undefined) headers["Content-Type"] = "application/json";
    if (idem) headers["Idempotency-Key"] = idem;
    if (prefer) headers.Prefer = prefer;
    const entry: DebugExchange = reactive({
      method,
      path,
      headers: { ...headers, Authorization: "Bearer [已隐藏]" },
      ...(body === undefined ? {} : { body: safe(body, credential.key) }),
    });
    round.calls.push(entry);
    if (round.calls.length > 100) {
      round.calls.shift();
      round.omitted++;
    }
    const started = performance.now();
    try {
      const response = await fetch(path, {
        method,
        headers,
        credentials: "omit",
        signal,
        body: body === undefined ? undefined : JSON.stringify(body),
      });
      entry.status = response.status;
      entry.location = response.headers.get("Location") || undefined;
      const text = await response.text();
      let data: any;
      try {
        data = text ? JSON.parse(text) : {};
      } catch {
        throw new Error(
          "服务未返回 JSON：" + safe(text.slice(0, 500), credential.key),
        );
      }
      entry.response = safe(data, credential.key);
      if (!response.ok)
        throw new Error(
          `HTTP ${response.status} · ${data.error?.code || "REQUEST_FAILED"}：${data.error?.message || "请求失败"}`,
        );
      return data;
    } catch (failure: any) {
      entry.error = signal?.aborted
        ? "已停止本次等待"
        : safe(failure.message, credential.key);
      throw failure;
    } finally {
      entry.milliseconds = Math.round(performance.now() - started);
    }
  }

  async function operate(
    round: DebugRound,
    fn: (signal: AbortSignal) => Promise<void>,
  ) {
    if (busy.value) return;
    active.value = round;
    busy.value = true;
    error.value = "";
    const current = new AbortController();
    controller = current;
    try {
      await fn(current.signal);
    } catch (failure: any) {
      if (!disposed)
        error.value = current.signal.aborted
          ? "已停止等待，后台 Run 不会取消；可继续查询，或使用原幂等键重试上次提交。"
          : safe(failure.message, secrets.get(round.id)?.key || "");
    } finally {
      if (controller === current) controller = undefined;
      busy.value = false;
    }
  }

  function update(round: DebugRound, data: any) {
    if (data?.run_id && data?.session_id)
      round.state = safe(data, secrets.get(round.id)!.key);
  }

  async function receipt(round: DebugRound, signal?: AbortSignal) {
    if (!round.state?.reply_id || round.displayed) return;
    await nextTick();
    if (disposed || signal?.aborted) return;
    await call(
      round,
      `/api/v1/sessions/${encodeURIComponent(round.state.session_id)}/delivery-receipts`,
      "POST",
      {
        reply_id: round.state.reply_id,
        status: "delivered",
        external_message_id: "api-debug:" + round.state.reply_id,
      },
      "api-debug:delivery:" + round.state.reply_id,
      undefined,
      signal,
    );
    round.displayed = true;
  }

  async function finishDisplay(round: DebugRound, signal: AbortSignal) {
    if (!pending(round) && autoReceipt.value) await receipt(round, signal);
  }

  function pause(signal: AbortSignal) {
    return new Promise<void>((resolve, reject) => {
      const abort = () => {
        clearTimeout(timer);
        reject(new DOMException("Aborted", "AbortError"));
      };
      const timer = setTimeout(() => {
        signal.removeEventListener("abort", abort);
        resolve();
      }, 1000);
      signal.addEventListener("abort", abort, { once: true });
      if (signal.aborted) abort();
    });
  }

  async function poll(
    round: DebugRound,
    signal: AbortSignal,
    immediate = false,
  ) {
    if (immediate)
      update(
        round,
        await call(
          round,
          `/api/v1/runs/${encodeURIComponent(round.state!.run_id)}`,
          "GET",
          undefined,
          undefined,
          undefined,
          signal,
        ),
      );
    while (pending(round) && !signal.aborted) {
      await pause(signal);
      update(
        round,
        await call(
          round,
          `/api/v1/runs/${encodeURIComponent(round.state!.run_id)}`,
          "GET",
          undefined,
          undefined,
          undefined,
          signal,
        ),
      );
    }
    await finishDisplay(round, signal);
  }

  async function post(round: DebugRound, signal: AbortSignal) {
    update(
      round,
      await call(
        round,
        "/api/v1/runs",
        "POST",
        round.body,
        round.idem,
        round.prefer,
        signal,
      ),
    );
    if (round.asynchronous && pending(round)) await poll(round, signal);
    else await finishDisplay(round, signal);
  }

  async function send(
    body: Record<string, any>,
    idem: string,
    prefer: string,
    asynchronous: boolean,
  ) {
    if (!apiKey.value.trim() || busy.value) return;
    const round = reactive<DebugRound>({
      id: crypto.randomUUID(),
      body: JSON.parse(JSON.stringify(body)),
      idem,
      prefer,
      asynchronous,
      calls: [],
      omitted: 0,
      claimed: {},
    });
    secrets.set(round.id, {
      key: apiKey.value.trim(),
      claims: new Map(),
      callbacks: new Map(),
    });
    rounds.value.unshift(round);
    await operate(round, (signal) => post(round, signal));
    return round;
  }

  async function decide(
    round: DebugRound,
    actionId: string,
    decision: "approve" | "reject",
    operator: string,
    reason: string,
    approvalKey: string,
  ) {
    await operate(round, async (signal) => {
      const body = {
        decision,
        operator_id: operator.trim(),
        reason: reason.trim() || undefined,
      };
      update(
        round,
        await call(
          round,
          `/api/v1/runs/${encodeURIComponent(round.state!.run_id)}/actions/${encodeURIComponent(actionId)}/decision`,
          "POST",
          body,
          "api-debug:decision:" + actionId,
          undefined,
          signal,
          approvalKey.trim(),
        ),
      );
      await poll(round, signal, true);
    });
  }

  async function claim(round: DebugRound, actionId: string) {
    await operate(round, async (signal) => {
      const data = await call(
        round,
        `/api/v1/runs/${encodeURIComponent(round.state!.run_id)}/actions/${encodeURIComponent(actionId)}/claim`,
        "POST",
        {},
        "api-debug:claim:" + actionId,
        undefined,
        signal,
      );
      secrets.get(round.id)!.claims.set(actionId, data.execution_token);
      round.claimed[actionId] = data.execution_context;
      update(
        round,
        await call(
          round,
          `/api/v1/runs/${encodeURIComponent(round.state!.run_id)}`,
          "GET",
          undefined,
          undefined,
          undefined,
          signal,
        ),
      );
    });
  }

  async function completeAction(
    round: DebugRound,
    actionId: string,
    status: string,
    output: unknown,
  ) {
    await operate(round, async (signal) => {
      const secret = secrets.get(round.id)!;
      const token = secret.claims.get(actionId);
      if (!token) throw new Error("请先认领本动作");
      const body = {
        results: [
          { action_id: actionId, execution_token: token, status, output },
        ],
      };
      const json = JSON.stringify(body);
      if (secret.callbacks.get(actionId)?.json !== json)
        secret.callbacks.set(actionId, { json, idem: crypto.randomUUID() });
      update(
        round,
        await call(
          round,
          `/api/v1/runs/${encodeURIComponent(round.state!.run_id)}/tool-results`,
          "POST",
          body,
          secret.callbacks.get(actionId)!.idem,
          undefined,
          signal,
        ),
      );
      await poll(round, signal, true);
    });
  }

  onUnmounted(() => {
    disposed = true;
    controller?.abort();
    secrets.clear();
  });
  return {
    rounds,
    active,
    busy,
    error,
    pending,
    send,
    claim,
    decide,
    completeAction,
    retry: (round: DebugRound) =>
      operate(round, (signal) => post(round, signal)),
    query: (round: DebugRound) =>
      operate(round, (signal) => poll(round, signal, true)),
    acknowledge: (round: DebugRound) =>
      operate(round, (signal) => receipt(round, signal)),
    stop: () => controller?.abort(),
    clearActive: () => {
      active.value = undefined;
    },
  };
}
