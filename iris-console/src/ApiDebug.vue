<script setup lang="ts">
import { computed, reactive, ref, watch, nextTick } from "vue";
import { confirmAction } from "./dialogs";
import { pretty, statusLabel } from "./api";
import { useApiDebug, type DebugRound } from "./api-debug";
import { useRoute } from "vue-router";

const route = useRoute();

const apiKey = ref(""),
  showKey = ref(false),
  agent = ref(typeof route.query.agent === "string" ? route.query.agent : ""),
  session = ref("");
const sender = ref(""),
  name = ref(""),
  message = ref("");
const messageMode = ref("single"),
  batch = ref("[]");
const context = ref("{}"),
  execution = ref("{}");
const clientId = ref(crypto.randomUUID()),
  idem = ref(crypto.randomUUID());
const mode = ref("blocking"),
  useDefault = ref(true),
  waitSeconds = ref(60),
  autoReceipt = ref(true);
const {
  rounds,
  active,
  busy,
  error,
  pending,
  send,
  retry,
  query,
  acknowledge,
  stop,
  clearActive,
  claim,
  decide,
  completeAction,
} = useApiDebug(apiKey, autoReceipt);
const actionForms = reactive<
  Record<string, { status: string; output: string }>
>({});
const origin = location.origin;

watch(
  () => active.value?.state?.session_id,
  (value) => {
    if (value) session.value = value;
  },
);
const blocked = computed(
  () =>
    active.value?.state?.session_id === session.value.trim() &&
    active.value?.state?.stop_reason !== "approval_required" &&
    ["queued", "running", "needs_action"].includes(active.value?.state?.status),
);

function object(raw: string, label: string) {
  let value;
  try {
    value = JSON.parse(raw || "{}");
  } catch {
    throw new Error(label + " 不是合法 JSON");
  }
  if (!value || Array.isArray(value) || typeof value !== "object")
    throw new Error(label + " 必须是 JSON 对象");
  return value;
}
const request = computed(() => {
  let field: "messages" | "timeout" | "extras" = "messages";
  try {
    let messages: any[];
    if (messageMode.value === "batch") {
      messages = JSON.parse(batch.value);
      if (!Array.isArray(messages) || !messages.length)
        throw new Error("消息数组需要至少一条新消息");
    } else {
      if (!message.value.trim()) throw new Error("填写发言后生成请求");
      messages = [
        {
          content: message.value,
          ...(sender.value.trim() ? { sender_id: sender.value.trim() } : {}),
          ...(name.value.trim() ? { sender_name: name.value.trim() } : {}),
          ...(clientId.value.trim()
            ? { client_message_id: clientId.value.trim() }
            : {}),
        },
      ];
    }
    field = "timeout";
    if (
      mode.value === "blocking" &&
      !useDefault.value &&
      (!Number.isInteger(waitSeconds.value) ||
        waitSeconds.value < 0 ||
        waitSeconds.value > 300)
    )
      throw new Error("等待时间需要是 0–300 的整数秒数");
    field = "extras";
    const body = {
      ...(session.value.trim()
        ? { session_id: session.value.trim() }
        : agent.value.trim()
          ? { agent: agent.value.trim() }
          : {}),
      messages,
      context: object(context.value, "context"),
      execution_context: object(execution.value, "execution_context"),
    };
    const prefer =
      mode.value === "async"
        ? "respond-async"
        : useDefault.value
          ? ""
          : "wait=" + waitSeconds.value;
    return { body, prefer, error: "" };
  } catch (failure: any) {
    return {
      body: null,
      prefer: "",
      field,
      error:
        failure instanceof SyntaxError
          ? "请检查消息数组的 JSON 格式"
          : failure.message,
    };
  }
});
const preview = computed(() =>
  pretty({
    method: "POST",
    url: origin + "/api/v1/runs",
    headers: {
      Authorization: "Bearer [填写的 API Key，已隐藏]",
      "Content-Type": "application/json",
      "Idempotency-Key": idem.value,
      ...(request.value.prefer ? { Prefer: request.value.prefer } : {}),
    },
    body: request.value.body,
  }),
);

function consume(round?: DebugRound) {
  if (!round?.state?.run_id || round.idem !== idem.value) return;
  message.value = "";
  batch.value = "[]";
  clientId.value = crypto.randomUUID();
  idem.value = crypto.randomUUID();
}
const connection = ref<HTMLDetailsElement>();
const keyInput = ref<HTMLInputElement>();
const workArea = ref<HTMLElement>();
const inputArea = ref<HTMLElement>();
const results = ref<HTMLElement>();
const extras = ref<HTMLDetailsElement>();
const sessionField = ref<HTMLDetailsElement>();
const participant = ref<HTMLDetailsElement>();
const timing = ref<HTMLDetailsElement>();
const hasContext = computed(() =>
  [context.value, execution.value].some(
    (value) => value.trim() && value.trim() !== "{}",
  ),
);
function collapseOptions() {
  for (const panel of [extras.value, participant.value, timing.value]) {
    if (panel) panel.open = false;
  }
}
function showWork() {
  nextTick(() => workArea.value?.scrollIntoView({ block: "start" }));
}
function focusMessage() {
  nextTick(() =>
    inputArea.value
      ?.querySelector<HTMLTextAreaElement>("textarea")
      ?.focus({ preventScroll: true }),
  );
  showWork();
}
function showResults() {
  viewingResults.value = true;
  nextTick(() => results.value?.focus({ preventScroll: true }));
  showWork();
}
async function submit() {
  if (busy.value) return;
  error.value = "";
  if (!apiKey.value.trim()) {
    error.value = "请填写应用 API Key";
    if (connection.value) connection.value.open = true;
    nextTick(() => keyInput.value?.focus());
    return;
  }
  if (!idem.value.trim()) {
    error.value = "请填写本次幂等键";
    if (extras.value) extras.value.open = true;
    showWork();
    return;
  }
  if (!request.value.body) {
    error.value = request.value.error;
    if (request.value.field === "extras" && extras.value)
      extras.value.open = true;
    if (request.value.field === "timeout" && timing.value)
      timing.value.open = true;
    showWork();
    return;
  }
  if (connection.value) connection.value.open = false;
  showKey.value = false;
  showResults();
  consume(
    await send(
      request.value.body,
      idem.value.trim(),
      request.value.prefer,
      mode.value === "async",
    ),
  );
  if (error.value && !active.value?.state && connection.value) {
    connection.value.open = true;
    connection.value.scrollIntoView({ block: "start" });
  }
}
async function retryRound(round: DebugRound) {
  await retry(round);
  consume(round);
}
async function freshSession() {
  if (
    (message.value.trim() || batch.value.trim() !== "[]" || hasContext.value) &&
    !(await confirmAction(
      "开始新会话？",
      "会清空当前发言和补充参数。已有调用记录仍保留在本页。",
      "开始新会话",
    ))
  )
    return;
  collapseOptions();
  previewOpen.value = viewingResults.value = false;
  if (connection.value) connection.value.open = true;
  if (sessionField.value) sessionField.value.open = false;
  nextTick(() => connection.value?.scrollIntoView({ block: "start" }));
  clearActive();
  session.value = "";
  message.value = "";
  batch.value = "[]";
  context.value = "{}";
  execution.value = "{}";
  clientId.value = crypto.randomUUID();
  idem.value = crypto.randomUUID();
  error.value = "";
}
const reviewers = reactive<
  Record<string, { operator: string; reason: string; key: string }>
>({});
function reviewer(id: string) {
  return (reviewers[id] ||= { operator: "", reason: "", key: "" });
}
function actionForm(id: string) {
  return (actionForms[id] ||= { status: "succeeded", output: "{}" });
}
async function fillAction(round: DebugRound, id: string) {
  try {
    const form = actionForm(id);
    await completeAction(round, id, form.status, JSON.parse(form.output));
  } catch {
    error.value = "工具结果需要合法 JSON";
  }
}
function reply(value: unknown) {
  if (typeof value === "string") return value;
  if (Array.isArray(value))
    return value
      .map((p) =>
        p.type === "text" ? p.text : `[${p.type}: ${p.resource_ref}]`,
      )
      .join("\n");
  return "";
}
const previewOpen = ref(false);
const viewingResults = ref(false);
function compose() {
  viewingResults.value = false;
  collapseOptions();
  previewOpen.value = false;
  focusMessage();
}
</script>

<template>
  <PageHeader
    eyebrow="ONLINE PLATFORM SIMULATOR"
    title="API 调试"
    class="debug-header"
  >
    <template #actions>
      <a class="button" href="/console/api" target="_blank" rel="noopener"
        >接口文档<AppIcon name="external" :size="15"
      /></a>
      <BaseButton type="button" :disabled="busy" @click="freshSession"
        ><AppIcon name="plus" />新会话</BaseButton
      >
    </template>
  </PageHeader>

  <details ref="connection" class="panel debug-connection" open>
    <summary>
      连接与会话
      <span class="muted"
        >{{ agent || "应用默认 Agent" }} ·
        {{ session ? "继续会话" : "新会话" }}</span
      >
    </summary>
    <div class="debug-connect-grid">
      <label
        >应用 API Key
        <div class="debug-key">
          <input
            ref="keyInput"
            v-model="apiKey"
            aria-label="应用 API Key"
            :type="showKey ? 'text' : 'password'"
            autocomplete="new-password"
            name="iris_debug_api_key"
            spellcheck="false"
            :disabled="busy"
            placeholder="粘贴在线服务平台使用的应用 Key"
          />
          <BaseButton type="button" size="small" @click="showKey = !showKey">{{
            showKey ? "隐藏" : "显示"
          }}</BaseButton>
        </div>
      </label>
      <label
        >Agent 接入标识<input
          v-model="agent"
          aria-label="Agent 接入标识"
          name="agent"
          autocomplete="off"
          :disabled="busy || !!session.trim()"
          placeholder="首轮可留空使用应用默认 Agent"
      /></label>
    </div>
    <details class="debug-session" ref="sessionField">
      <summary>
        {{ session ? "会话编号 · " + session : "使用已有会话（可选）" }}
      </summary>
      <label
        >Session ID<input
          v-model="session"
          aria-label="Session ID"
          name="session_id"
          autocomplete="off"
          :disabled="busy"
          placeholder="首次留空，返回后自动填入"
      /></label>
    </details>
    <p class="hint">
      Key 仅在本页使用，不写入调试记录。请求不携带管理员 Cookie。
    </p>
  </details>

  <div class="tabs debug-tabs" ref="workArea">
    <BaseButton
      :aria-pressed="!viewingResults"
      :class="{ active: !viewingResults }"
      :disabled="busy"
      @click="viewingResults = false"
      >填写请求</BaseButton
    >
    <BaseButton
      :aria-pressed="viewingResults"
      :class="{ active: viewingResults }"
      @click="showResults"
      >调用与返回 · {{ rounds.length }}</BaseButton
    >
  </div>
  <p v-if="error" role="alert" class="debug-error">{{ error }}</p>
  <div class="debug-grid">
    <div class="debug-input-column" v-show="!viewingResults">
      <section class="panel">
        <div class="section-title">
          <h2>{{ previewOpen ? "待发送请求" : "本轮输入" }}</h2>
          <BaseButton
            class="small"
            @click="
              previewOpen = !previewOpen;
              showWork();
            "
            :aria-expanded="previewOpen"
            ><AppIcon :name="previewOpen ? 'file' : 'code'" :size="16" />{{
              previewOpen ? "返回填写消息" : "请求 JSON"
            }}</BaseButton
          >
        </div>
        <form
          ref="inputArea"
          id="debug-run-request"
          class="form-stack"
          autocomplete="off"
          @submit.prevent="submit"
        >
          <div
            v-if="previewOpen"
            class="debug-preview"
            data-testid="debug-preview-panel"
          >
            <p class="hint">根据填写的内容生成，只读预览。API Key 始终隐藏。</p>
            <p v-if="request.error" class="hint">{{ request.error }}</p>
            <pre aria-label="待发送请求" data-testid="debug-request-preview">{{
              preview
            }}</pre>
          </div>
          <fieldset
            v-show="!previewOpen"
            :disabled="busy || previewOpen"
            class="form-stack debug-fields"
          >
            <details class="debug-participant" ref="participant">
              <summary>
                参与者与输入方式 ·
                {{
                  messageMode === "batch"
                    ? "消息数组"
                    : (name || sender || "默认参与者") +
                      "（" +
                      (sender || "默认 ID") +
                      "）"
                }}
              </summary>
              <div class="form-stack">
                <div class="form-grid">
                  <label
                    >sender_id<input v-model="sender" aria-label="sender_id"
                  /></label>
                  <label
                    >显示名 name<input
                      v-model="name"
                      aria-label="显示名 name"
                      placeholder="对应 sender_name"
                  /></label>
                </div>
                <label
                  >消息输入方式<BaseSelect
                    v-model="messageMode"
                    aria-label="消息输入方式"
                  >
                    <option value="single">单条发言</option>
                    <option value="batch">
                      消息数组 JSON（群聊 / 媒体引用）
                    </option>
                  </BaseSelect></label
                >
              </div>
            </details>
            <label v-if="messageMode === 'single'"
              >发言<textarea
                v-model="message"
                aria-label="发言"
                rows="3"
                placeholder="输入本轮发言；下一轮可换参与者继续"
              />
            </label>
            <label v-else
              >messages JSON<JsonEditor
                v-model="batch"
                aria-label="messages JSON"
                :rows="8"
            /></label>
          </fieldset>
          <div class="toolbar debug-submit">
            <div
              v-if="!previewOpen"
              role="group"
              aria-label="调用方式"
              class="debug-mode"
            >
              <label
                ><input
                  v-model="mode"
                  type="radio"
                  value="blocking"
                  aria-label="阻塞调用"
                />阻塞调用<small>本次请求等待结果</small></label
              >
              <label
                ><input
                  v-model="mode"
                  type="radio"
                  value="async"
                  aria-label="异步查询"
                />异步查询<small>立即返回，自动查询原 Run</small></label
              >
            </div>

            <BaseButton
              type="submit"
              variant="primary"
              :disabled="busy || blocked"
              >{{
                busy ? "正在等待…" : session ? "发送下一轮" : "发起调用"
              }}</BaseButton
            >
          </div>

          <fieldset
            v-show="!previewOpen"
            :disabled="busy || previewOpen"
            class="form-stack debug-fields debug-options"
          >
            <details class="debug-details" ref="timing">
              <summary>
                等待时间与交付回执<span
                  v-if="mode === 'blocking' && !useDefault"
                >
                  · 等待 {{ waitSeconds }} 秒</span
                ><span v-if="!autoReceipt"> · 手动回执</span>
              </summary>
              <div class="form-stack">
                <template v-if="mode === 'blocking'">
                  <label class="check-label"
                    ><input
                      v-model="useDefault"
                      type="checkbox"
                      aria-label="使用服务默认等待时间"
                    />使用服务默认等待时间</label
                  >
                  <label v-if="!useDefault"
                    >等待秒数<input
                      v-model.number="waitSeconds"
                      type="number"
                      min="0"
                      max="300"
                      step="1"
                      aria-label="等待秒数"
                  /></label>
                  <p class="hint">
                    服务默认60秒，可由部署修改。到期返回202时，点“继续查询原
                    Run”，无需重新提交消息。
                  </p>
                </template>
                <label class="check-label"
                  ><input
                    v-model="autoReceipt"
                    type="checkbox"
                    aria-label="展示后自动登记交付回执"
                  />展示后自动登记交付回执</label
                >
                <p class="hint">
                  仅表示回复已在本页展示，不会调用真实消息渠道发送。
                </p>
              </div>
            </details>
            <details ref="extras" class="debug-details">
              <summary>
                补充参数与消息编号<span v-if="hasContext"> · 已填补充参数</span>
              </summary>
              <div class="form-stack">
                <label
                  >context JSON<JsonEditor
                    v-model="context"
                    aria-label="context JSON"
                    :rows="5"
                /></label>
                <p class="hint">
                  补充业务信息；Agent 引用
                  <code v-pre>{{ context }}</code>
                  后供模型读取。空对象不会清空已有记忆。
                </p>
                <label
                  >execution_context JSON<JsonEditor
                    v-model="execution"
                    aria-label="execution_context JSON"
                    :rows="5"
                /></label>
                <p class="hint">
                  本轮平台确认的工具身份与范围，不进入模型。每轮显式发送；不要放
                  Key、密码或 Token。
                </p>
                <label v-if="messageMode === 'single'"
                  >client_message_id<input
                    v-model="clientId"
                    aria-label="client_message_id"
                /></label>
                <label
                  >Idempotency-Key<input
                    v-model="idem"
                    aria-label="Idempotency-Key"
                /></label>
              </div>
            </details>
          </fieldset>
          <p v-if="blocked" class="hint">
            当前 Run 尚待处理，请先继续查询或回填 caller
            结果；独立事项可新建会话。
          </p>
        </form>
      </section>
    </div>

    <section
      ref="results"
      tabindex="-1"
      aria-label="调用与返回"
      class="panel debug-history"
      v-show="viewingResults"
    >
      <div class="section-title">
        <h2>调用与返回</h2>
        <BaseButton v-if="busy" @click="stop">停止本页等待</BaseButton>
        <BaseButton v-else-if="!blocked" @click="compose" class="primary">{{
          session ? "填写下一轮" : "返回填写"
        }}</BaseButton>
      </div>
      <p class="hint">
        通过执行链路查看模型输入、工具和记忆。离开页面后，后台运行会继续。
      </p>
      <EmptyState
        v-if="!rounds.length"
        icon="code"
        title="等待第一次调用"
        description="填写 Key 和发言，预览请求后发送。会话编号会自动沿用。"
      />
      <article
        v-for="round in rounds"
        :key="round.id"
        class="debug-round"
        data-testid="debug-round"
      >
        <div class="debug-round-head">
          <StatusBadge
            :status="
              round.state?.status ||
              (busy && active?.id === round.id ? 'running' : 'failed')
            "
          />
          <span class="muted">{{
            round.asynchronous ? "异步查询" : "阻塞调用"
          }}</span>
          <a
            v-if="round.state?.run_id"
            class="text-link"
            :href="'/console/runs?id=' + encodeURIComponent(round.state.run_id)"
            target="_blank"
            rel="noopener"
            >执行链路<AppIcon name="external" :size="15"
          /></a>
        </div>

        <div v-for="(m, i) in round.body.messages" :key="i" class="debug-user">
          <small
            >{{ m.sender_name || m.sender_id || "默认参与者" }} ·
            {{ m.sender_id || "default" }}</small
          >
          <p>
            {{ typeof m.content === "string" ? m.content : pretty(m.content) }}
          </p>
        </div>
        <div v-if="round.state?.reply !== undefined" class="debug-reply">
          <small
            >reply ·
            {{ round.displayed ? "已登记本页展示" : "未登记交付" }}</small
          >
          <p>{{ reply(round.state.reply) }}</p>
        </div>
        <div v-if="round.state?.result !== undefined" class="debug-result">
          <small>result · 业务 JSON</small>
          <pre>{{ pretty(round.state.result) }}</pre>
        </div>
        <p v-if="round.state" class="mono debug-identifiers">
          {{ round.state.session_id }}<br />{{ round.state.run_id }}
        </p>
        <div class="toolbar">
          <BaseButton
            v-if="
              round.state &&
              (pending(round) || round.state.status === 'needs_action')
            "
            type="button"
            size="small"
            :disabled="busy"
            @click="query(round)"
            >继续查询原 Run</BaseButton
          >
          <BaseButton
            type="button"
            size="small"
            :disabled="busy"
            @click="retryRound(round)"
            >重试原提交</BaseButton
          >
          <BaseButton
            v-if="round.state?.reply_id && !round.displayed"
            type="button"
            size="small"
            :disabled="busy"
            @click="acknowledge(round)"
            >登记本页已展示</BaseButton
          >
        </div>
        <div
          v-for="action in round.state?.actions || []"
          :key="action.action_id"
          class="debug-action"
        >
          <div class="section-title">
            <h3>{{ action.execution_mode || "caller" }} · {{ action.tool }}</h3>
            <StatusBadge :status="action.state" />
          </div>
          <pre>{{ pretty(action.arguments) }}</pre>
          <div v-if="action.state === 'awaiting_approval'" class="form-stack">
            <p class="hint">
              发言人 {{ action.sender_ids?.join("、") }} · 截止
              {{
                new Date(action.expires_at).toLocaleString()
              }}。允许继续发送下一轮消息。
            </p>
            <label
              >审批 API Key（可选）<input
                v-model="reviewer(action.action_id).key"
                type="password"
                autocomplete="off"
                placeholder="留空使用本轮 Key，需审批权限"
            /></label>
            <label
              >平台审批人 ID<input
                maxlength="128"
                v-model="reviewer(action.action_id).operator"
                placeholder="后台审核人员标识"
            /></label>
            <label
              >审批备注（可选）<input
                maxlength="1024"
                v-model="reviewer(action.action_id).reason"
            /></label>
            <p class="hint">
              {{
                action.execution_mode === "caller"
                  ? "通过后才能认领并执行。"
                  : "通过后将实际调用工具，请先核对参数。"
              }}
            </p>
            <div class="toolbar">
              <BaseButton
                type="button"
                size="small"
                :disabled="busy || !reviewer(action.action_id).operator.trim()"
                @click="
                  decide(
                    round,
                    action.action_id,
                    'reject',
                    reviewer(action.action_id).operator,
                    reviewer(action.action_id).reason,
                    reviewer(action.action_id).key,
                  )
                "
                >拒绝</BaseButton
              >
              <BaseButton
                type="button"
                size="small"
                class="primary"
                :disabled="busy || !reviewer(action.action_id).operator.trim()"
                @click="
                  decide(
                    round,
                    action.action_id,
                    'approve',
                    reviewer(action.action_id).operator,
                    reviewer(action.action_id).reason,
                    reviewer(action.action_id).key,
                  )
                "
                >通过本次调用</BaseButton
              >
            </div>
          </div>
          <p v-else class="hint">
            认领不会执行业务；请在平台实际执行，再回填真实结果。unknown
            写操作需通过运行记录核实。
          </p>
          <BaseButton
            v-if="
              ['requested', 'executing'].includes(action.state) &&
              !round.claimed[action.action_id]
            "
            type="button"
            size="small"
            :disabled="busy"
            @click="claim(round, action.action_id)"
            >认领动作</BaseButton
          >
          <template
            v-if="
              round.claimed[action.action_id] && action.state === 'executing'
            "
          >
            <details>
              <summary>工具受信执行上下文</summary>
              <pre>{{ pretty(round.claimed[action.action_id]) }}</pre>
            </details>
            <label
              >实际执行状态<BaseSelect
                v-model="actionForm(action.action_id).status"
                :aria-label="'执行状态 ' + action.action_id"
                :disabled="busy"
              >
                <option value="succeeded">成功 succeeded</option>
                <option value="failed">明确失败 failed</option>
                <option value="unknown">结果未知 unknown</option>
              </BaseSelect></label
            >
            <label
              >工具结果 JSON<JsonEditor
                v-model="actionForm(action.action_id).output"
                :aria-label="'工具结果 ' + action.action_id"
                :readonly="busy"
                :rows="5"
            /></label>
            <BaseButton
              type="button"
              size="small"
              :disabled="busy"
              @click="fillAction(round, action.action_id)"
              >回填实际结果并继续</BaseButton
            >
          </template>
        </div>
        <details v-if="round.state" class="debug-details">
          <summary>当前 Run 原始 JSON</summary>
          <pre>{{ pretty(round.state) }}</pre>
        </details>
        <details class="debug-details">
          <summary>
            HTTP 调用记录 · {{ round.calls.length + round.omitted }} 次
          </summary>
          <p v-if="round.omitted" class="hint">
            已省略较早的 {{ round.omitted }} 次，仅保留最近100次请求。
          </p>
          <details
            v-for="(call, index) in round.calls"
            :key="index"
            class="debug-exchange"
          >
            <summary>
              <span class="mono">{{ call.method }} {{ call.path }}</span
              ><span
                >{{ call.status || (call.error ? "中断" : "等待中") }} ·
                {{
                  call.milliseconds === undefined
                    ? "…"
                    : call.milliseconds + " ms"
                }}</span
              >
            </summary>
            <small>请求 · 凭据隐藏</small>
            <pre>{{
              pretty({
                headers: call.headers,
                ...(call.body === undefined ? {} : { body: call.body }),
              })
            }}</pre>
            <small
              >响应{{
                call.location ? " · Location: " + call.location : ""
              }}</small
            >
            <pre>{{
              call.response === undefined
                ? call.error || "等待响应…"
                : pretty(call.response)
            }}</pre>
            <p v-if="call.error" class="debug-error">{{ call.error }}</p>
          </details>
        </details>
      </article>
    </section>
  </div>
</template>

<style scoped>
.debug-connect-grid {
  display: grid;
  grid-template-columns: repeat(2, minmax(0, 1fr));
  gap: 14px;
}
.debug-key {
  display: flex;
  gap: 6px;
}
.debug-key input {
  min-width: 0;
  flex: 1;
}
.debug-grid {
  display: grid;
  grid-template-columns: minmax(0, 1fr);
  gap: 18px;
  align-items: start;
}
.debug-input-column {
  display: grid;
  gap: 18px;
  min-width: 0;
}
.debug-fields {
  border: 0;
  padding: 0;
  margin: 0;
  min-width: 0;
}
.debug-details > summary,
.debug-preview summary {
  padding: 2px 0;
  cursor: pointer;
  font-weight: 550;
}
.debug-details > .form-stack {
  margin-top: 10px;
}
.debug-mode {
  display: grid;
  grid-template-columns: 1fr 1fr;
  gap: 8px;
}
.debug-mode label {
  border: 1px solid var(--line);
  border-radius: 8px;
  padding: 8px 12px;
  display: block;
  cursor: pointer;
}
.debug-mode input {
  width: auto;
  margin-right: 6px;
}
.debug-mode small {
  display: block;
  color: var(--muted);
  margin-top: 2px;
}
.debug-history {
  min-width: 0;
}
.debug-history > .hint {
  margin-bottom: 16px;
}
.debug-round {
  border: 1px solid var(--line);
  border-radius: 10px;
  padding: 16px;
  margin-top: 14px;
  display: grid;
  gap: 12px;
}
.debug-round > *,
.debug-action > * {
  min-width: 0;
  overflow-wrap: anywhere;
}
.debug-round-head {
  display: flex;
  align-items: center;
  gap: 10px;
  flex-wrap: wrap;
}
.debug-round-head a {
  margin-left: auto;
  color: var(--color-primary, #2563eb);
}
.debug-identifiers {
  color: var(--muted);
  overflow-wrap: anywhere;
  line-height: 1.7;
}
.debug-user,
.debug-reply,
.debug-result {
  padding: 12px;
  border-radius: 8px;
  background: #f2f6fc;
}
.debug-reply {
  background: #edf5ff;
}
.debug-user small,
.debug-reply small,
.debug-result small {
  color: var(--muted);
  display: block;
  margin-bottom: 6px;
}
.debug-user p,
.debug-reply p {
  white-space: pre-wrap;
  overflow-wrap: anywhere;
  line-height: 1.7;
}
.debug-action {
  border: 1px solid var(--line);
  padding: 12px;
  border-radius: 8px;
  display: grid;
  gap: 10px;
}
.debug-exchange {
  border-top: 1px solid var(--line);
  padding: 8px 0;
}
.debug-exchange summary {
  display: flex;
  justify-content: space-between;
  flex-wrap: wrap;
  gap: 6px;
  cursor: pointer;
}
.debug-exchange summary .mono {
  overflow-wrap: anywhere;
  min-width: 0;
}
.debug-exchange small {
  display: block;
  margin-top: 12px;
}
.debug-grid pre {
  max-height: 420px;
  overflow: auto;
  white-space: pre-wrap;
  overflow-wrap: anywhere;
  padding: 12px;
  border-radius: 6px;
  background: #f6f8fc;
  border: 1px solid var(--line);
  margin: 8px 0 0;
  line-height: 1.6;
}
.debug-error {
  margin: 10px 0;
  color: #a63737;
  font-size: 13px;
  overflow-wrap: anywhere;
}

@media (max-width: 640px) {
  .debug-connect-grid {
    grid-template-columns: 1fr;
  }

  .debug-round {
    padding: 12px;
  }
  .debug-mode small {
    display: none;
  }
}

.debug-header {
  margin-bottom: 14px;
}
.debug-connection {
  padding: 14px 18px;
  margin-bottom: 10px;
  overflow-wrap: anywhere;
}
.debug-connection > summary span {
  margin-left: 8px;
  font-size: 12px;
}
.debug-session {
  padding: 10px 0 4px;
}
.debug-session summary {
  font-size: 12px;
}
.debug-connection .hint {
  margin: 4px 0 0;
}
.debug-tabs {
  scroll-margin-top: 12px;
  margin-bottom: 12px;
}
.debug-input-column .section-title,
.debug-history .section-title {
  margin-bottom: 10px;
}
.debug-input-column .form-stack {
  gap: 12px;
}
.debug-participant,
.debug-details {
  padding: 0;
  overflow-wrap: anywhere;
}
.debug-submit {
  justify-content: flex-end;
  gap: 14px;
}
.debug-submit .debug-mode {
  flex: 1;
}
.debug-options {
  border-top: 1px solid var(--line);
  padding-top: 12px;
}
.debug-history:focus {
  outline: none;
}
@media (max-width: 640px) {
  .debug-header {
    flex-direction: row;
    align-items: center;
    gap: 4px;
    margin-bottom: 10px;
  }
  .debug-header :deep(.toolbar) {
    gap: 5px;
    width: auto;
  }
  .debug-header :deep(.toolbar > *) {
    padding: 6px 8px;
    font-size: 12px;
  }
  .debug-header :deep(h1) {
    font-size: 18px;
  }
  .debug-connection summary {
    font-size: 12px;
  }
  .debug-connect-grid {
    gap: 8px;
  }
  .debug-connection[open] > summary {
    margin-bottom: 8px;
  }
  .debug-session {
    padding: 6px 0 0;
  }
  .debug-connection {
    padding: 12px;
  }
  .debug-connection .hint {
    font-size: 11px;
  }
  .debug-submit .debug-mode {
    flex-basis: 100%;
  }
  .debug-submit button {
    width: 100%;
  }
}
@media (max-height: 720px) {
  .debug-header {
    margin-bottom: 10px;
  }
  .debug-connection {
    padding-block: 10px;
    margin-bottom: 4px;
  }
  .debug-connection[open] > summary {
    margin-bottom: 8px;
  }
  .debug-session {
    padding: 6px 0 0;
  }
  .debug-tabs {
    margin-bottom: 8px;
  }
  .debug-tabs button {
    padding-block: 8px;
  }
  .debug-input-column > .panel {
    padding-block: 12px;
  }
  .debug-input-column .form-stack {
    gap: 8px;
  }
  .debug-input-column .section-title {
    margin-bottom: 4px;
  }
  .debug-fields textarea[aria-label="发言"] {
    height: 64px;
  }
  .debug-mode small {
    display: none;
  }
  .debug-submit {
    gap: 8px;
  }
}
</style>
