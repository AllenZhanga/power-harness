<script setup lang="ts">
import { mobile } from "./viewport";
import ChatOptions from "./components/ChatOptions.vue";
import AttachmentManager from "./AttachmentManager.vue";
import ExecutionTimeline from "./components/ExecutionTimeline.vue";
import { runEvents, type RunEvent } from "./run-events";
import MarkdownReply from "./components/MarkdownReply.vue";
import { confirmAction } from "./dialogs";
import { computed, ref, onMounted, onUnmounted, nextTick, watch } from "vue";
import {
  can,
  api,
  act,
  error,
  notice,
  pretty,
  statusLabel,
  uploadMedia,
  time,
} from "./api";
import { useRoute, useRouter } from "vue-router";
import { restoreConversation } from "./playground-history";
const emit = defineEmits<{ "run-change": [] }>();
const route = useRoute(),
  router = useRouter();
const inspectorOpen = ref(false);
const agents = ref<any[]>([]),
  agent = ref(""),
  loadingAgents = ref(true),
  sender = ref("default"),
  senderName = ref(""),
  context = ref("{}"),
  input = ref(""),
  session = ref(""),
  run = ref<any>(null),
  messages = ref<any[]>([]),
  rounds = ref<any[]>([]),
  memory = ref<any>({}),
  attachments = ref<any[]>([]),
  uploading = ref(false),
  sending = ref(false),
  simulateTools = ref(false),
  trialSession = ref(false),
  simOutputs = ref<Record<string, string>>({}),
  simulating = ref(false),
  timer = ref<any>(null),
  history = ref<HTMLElement>(),
  activeRuns = ref<string[]>([]),
  finished = new Set<string>();
const optionsOpen = ref(false);
const composer = ref<HTMLTextAreaElement>();
const selected = computed(() =>
  agents.value.find((a) => a.config_key === agent.value),
);
const starters = computed(() => {
  const text = selected.value?.published_document?.conversation_starters;
  return typeof text === "string"
    ? text
        .split("\n")
        .map((line) => line.trim())
        .filter(Boolean)
        .slice(0, 3)
    : [];
});
function startQuestion(question: string) {
  if (input.value || sending.value) return;
  input.value = question;
  composer.value?.focus();
}
function showHistory() {
  historyOpen.value = true;
  loadSessions();
}
watch(mobile, (active) => {
  optionsOpen.value = false;
  if (!active && composer.value) composer.value.style.height = "";
});
function fitComposer() {
  const el = composer.value;
  if (!el) return;
  if (mobile.value) {
    el.style.height = "auto";
    el.style.height = el.scrollHeight + "px";
  }
}
watch([mobile, input, composer], fitComposer, { flush: "post" });
onMounted(() => window.addEventListener("resize", fitComposer));
onUnmounted(() => window.removeEventListener("resize", fitComposer));
// Keep the last reply visible on keyboard resize without moving a reader
// who has scrolled up to an earlier turn.
watch(history, (pane, _, cleanup) => {
  if (!pane) return;
  let height = pane.clientHeight;
  const observer = new ResizeObserver(() => {
    if (mobile.value && pane.scrollHeight - pane.scrollTop - height < 32)
      pane.scrollTop = pane.scrollHeight;
    height = pane.clientHeight;
  });
  observer.observe(pane);
  cleanup(() => observer.disconnect());
});
const events = ref<RunEvent[]>([]);
const traceError = ref(false);
watch(
  [inspectorOpen, run],
  async ([open, current], [, previous], onCleanup) => {
    if (current?.id !== previous?.id) events.value = [];
    if (!open || !current) return;
    let stale = false;
    onCleanup(() => (stale = true));
    try {
      const rows = await runEvents(current.id);
      if (!stale) {
        events.value = rows;
        traceError.value = false;
      }
    } catch {
      if (!stale) traceError.value = true;
    }
  },
);
const sessions = ref<any[]>([]),
  sessionQuery = ref(""),
  historyOpen = ref(false),
  setupOpen = ref(false),
  historyLoading = ref(false),
  historyError = ref(""),
  hasMore = ref(false),
  opening = ref(false);
let sessionCursor = 0,
  appliedQuery = "",
  historySequence = 0,
  viewGeneration = 0,
  mounted = false;
let alive = true;
const checked = ref<string[]>([]);
async function deleteSessions() {
  const items = sessions.value
    .filter((s) => checked.value.includes(s.id))
    .map(({ id, version }) => ({ id, version }));
  if (!items.length || opening.value || sending.value || uploading.value)
    return;
  const current = items.some((item) => item.id === session.value);
  if (current && !(await canChangeSession())) return;
  if (
    !(await confirmAction(
      "删除会话？",
      "将永久删除所选 " +
        items.length +
        " 个会话、消息和运行记录。若有会话正在运行或受保护，本次全部保留。",
      "删除会话",
    ))
  )
    return;
  opening.value = true;
  try {
    await act(async () => {
      if (items.length === 1)
        await api(
          `/sessions/${items[0].id}?expected_version=${items[0].version}`,
          "DELETE",
        );
      else await api("/sessions/delete-selected", "POST", { sessions: items });
      if (current) {
        resetState();
        await router.replace({ query: { agent: agent.value } });
      }
      await loadSessions();
      emit("run-change");
      notice.value = "已删除 " + items.length + " 个会话";
    });
  } finally {
    opening.value = false;
  }
}
async function loadSessions(more = false) {
  const query = sessionQuery.value.trim();
  more = more && query === appliedQuery;
  const sequence = ++historySequence;
  historyLoading.value = true;
  historyError.value = "";
  if (!more) {
    checked.value = [];
    sessions.value = [];
    hasMore.value = false;
  }
  try {
    const out = await api(
      `/sessions?limit=20&cursor=${more ? sessionCursor : 0}&q=${encodeURIComponent(query)}`,
    );
    if (sequence !== historySequence) return;
    sessions.value = more
      ? [
          ...new Map(
            [...sessions.value, ...out.items].map((s: any) => [s.id, s]),
          ).values(),
        ]
      : out.items;
    sessionCursor = out.next_cursor;
    appliedQuery = query;
    hasMore.value = out.has_more;
  } catch (e: any) {
    if (sequence === historySequence) historyError.value = e.message;
  } finally {
    if (sequence === historySequence) historyLoading.value = false;
  }
}
function canChangeSession() {
  return (
    (!input.value.trim() && !attachments.value.length) ||
    confirmAction(
      "切换会话？",
      "切换会话会清除尚未发送的内容和附件。",
      "切换会话",
    )
  );
}
async function openSession(id: string) {
  if (
    !alive ||
    opening.value ||
    sending.value ||
    uploading.value ||
    id === session.value
  )
    return;
  if (!(await canChangeSession())) {
    if (route.query.session === id)
      await router.replace({ query: { session: session.value || undefined } });
    return;
  }
  opening.value = true;
  resetState();
  const generation = viewGeneration;
  try {
    const [saved, allRuns, stored] = await Promise.all([
      api(`/sessions/${id}`),
      api(`/sessions/${id}/runs`),
      (async () => {
        const all: any[] = [];
        let cursor = 0;
        while (true) {
          const page = await api(`/sessions/${id}/messages?cursor=${cursor}`);
          all.push(...page.items);
          if (page.items.length < 100) return all;
          cursor = page.next_cursor;
        }
      })(),
    ]);
    if (generation !== viewGeneration) return;
    session.value = id;
    simulateTools.value =
      saved.config_snapshot?._playground_simulation === true;
    trialSession.value = !!(
      saved.config_snapshot?._trial_execution_id ||
      saved.config_snapshot?._simulation
    );
    agent.value = saved.agent_key;
    memory.value = saved.working_state || {};
    messages.value = restoreConversation(stored, allRuns.items);
    for (const r of allRuns.items)
      if (r.result?.reply !== undefined || r.result?.result !== undefined)
        finished.add(r.id);
    const lastUser = [...stored].reverse().find((m: any) => m.actor === "user");
    if (lastUser) {
      sender.value = lastUser.sender_id || "default";
      senderName.value = lastUser.sender_name || "";
    }
    const latest = allRuns.items.at(-1);
    run.value = latest || null;
    activeRuns.value = allRuns.items
      .filter((r: any) =>
        ["queued", "running", "needs_action"].includes(r.status),
      )
      .map((r: any) => r.id);
    if (latest) await refresh(latest.id, generation);
    if (generation !== viewGeneration) return;
    for (const r of allRuns.items)
      if (["queued", "running"].includes(r.status)) watchRun(r.id);
    historyOpen.value = false;
    await router.push({ query: { session: id } });
    await scroll();
  } finally {
    opening.value = false;
  }
}
async function load() {
  try {
    agents.value = (await api("/configs?kind=agent")).items.filter(
      (a: any) => a.status === "active" && a.published_version_id,
    );
  } finally {
    loadingAgents.value = false;
  }
  selectAgent();
}
function selectAgent() {
  if (
    typeof route.query.agent === "string" &&
    agents.value.some((a) => a.config_key === route.query.agent)
  )
    agent.value = route.query.agent;
  if (!agents.value.some((a) => a.config_key === agent.value)) {
    agent.value = agents.value[0]?.config_key || "";
  }
}
function nearBottom() {
  const pane = history.value;
  return pane && pane.scrollHeight - pane.scrollTop - pane.clientHeight < 32;
}
async function scroll() {
  await nextTick();
  history.value?.scrollTo({
    top: history.value.scrollHeight,
    behavior: "smooth",
  });
}
const sources = new Map<string, EventSource>();
const acknowledged = new Set<string>();
const deliveries = new Map<string, Promise<void>>();
const drafts = ref<Record<string, string>>({});
function replyText(value: unknown): string {
  if (typeof value === "string") return value;
  if (Array.isArray(value))
    return value
      .map((part) =>
        part.type === "text"
          ? part.text
          : part.type === "image"
            ? "[图片附件]"
            : "[音频附件]",
      )
      .join("");
  return "";
}
function acknowledge(sessionId: string, replyId: string) {
  if (acknowledged.has(replyId)) return Promise.resolve();
  if (deliveries.has(replyId)) return deliveries.get(replyId)!;
  const pending = (async () => {
    await nextTick();
    if (
      session.value !== sessionId ||
      !messages.value.some((m) => m.reply_id === replyId && m.delivery_pending)
    )
      return;
    await api(
      `/sessions/${sessionId}/delivery-receipts`,
      "POST",
      { reply_id: replyId, status: "delivered" },
      "console-delivery:" + replyId,
    );
    acknowledged.add(replyId);
  })().finally(() => deliveries.delete(replyId));
  deliveries.set(replyId, pending);
  return pending;
}
function watchRun(id: string) {
  if (sources.has(id)) return;
  const generation = viewGeneration;
  const source = new EventSource(`/admin/v1/runs/${id}/stream`);
  sources.set(id, source);
  source.addEventListener("reply.reset", () => {
    if (generation === viewGeneration) delete drafts.value[id];
  });
  source.addEventListener("reply.delta", (event) => {
    if (generation !== viewGeneration) return;
    const follow = nearBottom();
    drafts.value[id] =
      (drafts.value[id] || "") + JSON.parse((event as MessageEvent).data).delta;
    if (follow)
      nextTick(() => {
        const pane = history.value;
        if (generation === viewGeneration && pane)
          pane.scrollTop = pane.scrollHeight;
      });
  });
  for (const name of ["run.completed", "run.stopped", "run.paused"])
    source.addEventListener(name, () => {
      if (generation !== viewGeneration) return;
      source.close();
      sources.delete(id);
      refresh(id)
        .then(() => {
          if (historyOpen.value) return loadSessions();
        })
        .catch((e) => (error.value = e.message));
    });
  source.addEventListener("stream.error", (event) => {
    if (generation !== viewGeneration) return;
    source.close();
    sources.delete(id);
    delete drafts.value[id];
    error.value = JSON.parse((event as MessageEvent).data).error.message;
  });
  source.onerror = () => {
    if (generation !== viewGeneration) return;
    if (source.readyState === EventSource.CLOSED) {
      sources.delete(id);
      refresh(id).catch((e) => (error.value = e.message));
    }
  };
}
function onEnter(event: KeyboardEvent) {
  // 输入法用回车确认候选词时，不能同时发送消息。
  if (mobile.value || event.isComposing || event.keyCode === 229) return;
  event.preventDefault();
  send();
}
async function send() {
  if (!agent.value) return;
  if (trialSession.value || opening.value || sending.value || uploading.value)
    return;
  if (!input.value.trim() && !attachments.value.length) return;
  sending.value = true;
  const generation = viewGeneration;
  await act(async () => {
    await Promise.all([...deliveries.values()]);
    if (generation !== viewGeneration) return;
    if (run.value?.output?.reply_id && finished.has(run.value.id)) {
      await acknowledge(session.value, run.value.output.reply_id);
    }
    const content = attachments.value.length
      ? [
          ...(input.value.trim() ? [{ type: "text", text: input.value }] : []),
          ...attachments.value.map((a) => ({
            type: a.type,
            resource_ref: a.ref,
            mime_type: a.mime,
          })),
        ]
      : input.value;
    const body: any = {
      messages: [
        {
          sender_id: sender.value.trim() || "default",
          ...(senderName.value.trim()
            ? { sender_name: senderName.value.trim() }
            : {}),
          content,
        },
      ],
      context: JSON.parse(context.value || "{}"),
    };
    if (simulateTools.value) body.simulate_tools = true;
    if (session.value) body.session_id = session.value;
    else body.agent = agent.value;
    const out = await api("/playground/runs", "POST", body);
    if (generation !== viewGeneration) return;
    session.value = out.session_id;
    await router.replace({ query: { session: session.value } });
    activeRuns.value.push(out.run_id);
    watchRun(out.run_id);
    messages.value.push({
      role: "user",
      sender: senderName.value.trim() || sender.value.trim() || "default",
      text: input.value,
      attachments: [...attachments.value],
    });
    input.value = "";
    attachments.value = [];
    await refresh(out.run_id);
    await scroll();
    if (historyOpen.value) await loadSessions();
  });
  sending.value = false;
}
async function refresh(id?: string, generation = viewGeneration) {
  for (const rid of id ? [id] : activeRuns.value) {
    const r = await api("/runs/" + rid);
    if (generation !== viewGeneration) return;
    if (!run.value || r.run_seq >= run.value.run_seq) {
      const currentRounds = (await api(`/runs/${rid}/rounds`)).items;
      if (generation !== viewGeneration) return;
      if (!run.value || r.run_seq >= run.value.run_seq) {
        if (
          activeRuns.value.includes(rid) &&
          (r.id !== run.value?.id || r.status !== run.value?.status)
        )
          emit("run-change");
        run.value = r;
        rounds.value = currentRounds;
      }
    }
    memory.value = r.working_state || {};
    // Replace the draft and display the final reply in the same render.
    const follow = !drafts.value[rid] || nearBottom();
    if (["queued", "running"].includes(r.status)) {
      if (!sources.has(rid)) watchRun(rid);
    } else {
      delete drafts.value[rid];
    }
    if (!["queued", "running", "needs_action"].includes(r.status)) {
      activeRuns.value = activeRuns.value.filter((id) => id !== rid);
    }
    if (
      (r.output?.reply || r.output?.result !== undefined) &&
      !finished.has(rid)
    ) {
      finished.add(rid);
      messages.value.push({
        role: "assistant",
        run_id: rid,
        text: r.output.reply,
        result: r.output.result,

        status: r.status,
        reply_id: r.output.reply_id,
        delivery_pending: true,
      });
      if (follow) await scroll();
    }
    if (!trialSession.value && r.output?.reply_id && finished.has(rid))
      await acknowledge(r.session_id, r.output.reply_id);
  }
}
async function cancel() {
  if (run.value)
    await act(async () => {
      await api(`/runs/${run.value.id}/cancel`, "POST");
      await refresh(run.value.id);
    });
}
async function simulate(a: any, status: string) {
  if (
    simulating.value ||
    !simulateTools.value ||
    run.value?.mode !== "tool_simulation"
  )
    return;
  const id = run.value.id;
  simulating.value = true;
  try {
    await act(async () => {
      let output = {};
      if (status === "succeeded") {
        try {
          output = JSON.parse(simOutputs.value[a.id]?.trim() || "{}");
        } catch {
          throw new Error("请填写合法的 JSON 模拟结果");
        }
      }
      await api(
        `/runs/${id}/actions/${a.id}/simulate`,
        "POST",
        a.status === "awaiting_approval"
          ? { decision: status }
          : {
              status,
              output,
            },
      );
      if (run.value?.id === id) await refresh(id);
    });
  } finally {
    simulating.value = false;
  }
}
async function upload(e: Event) {
  const file = (e.target as HTMLInputElement).files?.[0];
  if (!file) return;
  uploading.value = true;
  await act(async () => {
    const mime = file.type || "text/plain";
    const ready = await uploadMedia(file);
    attachments.value.push({
      ref: ready.id,
      mime,
      name: file.name,
      preview:
        mobile.value && /^image\/(png|jpeg|webp)$/.test(mime)
          ? URL.createObjectURL(file)
          : undefined,
      type: mime.startsWith("image/")
        ? "image"
        : mime.startsWith("audio/")
          ? "audio"
          : "file",
    });
  });
  uploading.value = false;
  (e.target as HTMLInputElement).value = "";
}
function releasePreviews(files: any[]) {
  for (const file of files) if (file.preview) URL.revokeObjectURL(file.preview);
}
watch(attachments, (current, previous) => {
  releasePreviews(previous.filter((file) => !current.includes(file)));
});
onUnmounted(() => releasePreviews(attachments.value));
function forgetFile(id: string) {
  attachments.value = attachments.value.filter((a) => a.ref !== id);
}
async function clearAttachments() {
  if (
    !(await confirmAction(
      "清除附件？",
      "将永久删除输入框中的未发送附件。",
      "清除附件",
    ))
  )
    return;
  uploading.value = true;
  try {
    await act(async () => {
      for (const file of attachments.value) {
        await api(`/media/${file.ref}?expected_status=ready`, "DELETE");
        forgetFile(file.ref);
      }
    });
  } finally {
    uploading.value = false;
  }
}
function resetState() {
  viewGeneration++;
  for (const source of sources.values()) source.close();
  sources.clear();
  drafts.value = {};
  session.value = "";
  simulateTools.value = false;
  trialSession.value = false;
  simOutputs.value = {};
  run.value = null;
  messages.value = [];
  activeRuns.value = [];
  rounds.value = [];
  memory.value = {};
  finished.clear();
  attachments.value = [];
  input.value = "";
  context.value = "{}";
}
async function reset() {
  if (
    opening.value ||
    sending.value ||
    uploading.value ||
    !(await canChangeSession())
  )
    return;
  resetState();
  if (!agents.value.some((a) => a.config_key === agent.value))
    agent.value = agents.value[0]?.config_key || "";
  await router.push({ query: { agent: agent.value } });
}
onMounted(() => {
  act(async () => {
    await load();
    if (!alive) return;
    mounted = true;
    if (typeof route.query.session === "string")
      await openSession(route.query.session);
  });
  timer.value = setInterval(() => {
    if (activeRuns.value.length)
      Promise.all(
        activeRuns.value
          .filter((id) => !sources.has(id))
          .map((id) => refresh(id)),
      ).catch((e) => (error.value = e.message));
  }, 1800);
});
onUnmounted(() => {
  alive = false;
  viewGeneration++;
  historySequence++;
  clearInterval(timer.value);
  for (const source of sources.values()) source.close();
});
watch(
  () => [route.query.session, route.query.agent] as const,
  async ([id]) => {
    if (route.path !== "/" || !mounted) return;
    if (typeof id === "string" && id !== session.value)
      act(() => openSession(id));
    else if (id === undefined) {
      if (session.value) {
        if (!(await canChangeSession())) {
          await router.replace({ query: { session: session.value } });
          return;
        }
        resetState();
      }
      selectAgent();
    }
  },
);
</script>
<template>
  <PageHeader
    v-if="!mobile"
    class="playground-head"
    eyebrow="WORKSPACE"
    title="工作台"
    ><template #actions
      ><AttachmentManager v-if="can('media.manage')" @removed="forgetFile" />
      <BaseButton @click="showHistory"
        ><AppIcon name="history" />历史会话</BaseButton
      ><RouterLink
        v-if="agent && can('app.manage')"
        class="button"
        :to="{ path: '/api-debug', query: { agent } }"
        >API 调试</RouterLink
      ><BaseButton
        class="primary"
        :disabled="opening || sending || uploading"
        @click="reset"
        ><AppIcon name="plus" />新会话</BaseButton
      ></template
    ></PageHeader
  >
  <slot v-if="!mobile" name="summary" />
  <BaseDrawer v-model="historyOpen" title="历史会话" :busy="opening"
    ><div class="session-browser">
      <form class="session-search" @submit.prevent="loadSessions()">
        <input
          aria-label="搜索历史会话"
          v-model="sessionQuery"
          placeholder="消息、Agent 或会话 ID"
          maxlength="200"
        />
        <BaseButton class="small" :disabled="historyLoading">搜索</BaseButton>
      </form>
      <BaseButton
        class="small"
        :disabled="historyLoading"
        @click="loadSessions()"
        >刷新历史会话</BaseButton
      >
      <div class="toolbar" v-if="sessions.length && can('history.manage')">
        <BaseButton
          class="small"
          :disabled="opening || historyLoading"
          @click="
            checked = checked.length
              ? []
              : sessions
                  .filter((s) => s.console_session)
                  .slice(0, 50)
                  .map((s) => s.id)
          "
          >{{
            checked.length ? "取消选择" : "选择调试会话（最多 50 个）"
          }}</BaseButton
        >
        <BaseButton
          class="small danger"
          :disabled="
            !checked.length || historyLoading || opening || sending || uploading
          "
          @click="deleteSessions"
          >删除所选（{{ checked.length }}）</BaseButton
        >
      </div>
      <p v-if="historyError" class="error" role="alert">{{ historyError }}</p>
      <p v-if="historyLoading" role="status" class="hint">正在读取会话…</p>
      <div class="session-list" aria-label="历史会话列表">
        <div v-for="s in sessions" :key="s.id" class="history-row">
          <input
            v-if="can('history.manage') && s.console_session"
            type="checkbox"
            v-model="checked"
            :aria-label="'选择会话 ' + s.title"
            :value="s.id"
            :disabled="
              opening || (checked.length >= 50 && !checked.includes(s.id))
            "
          />
          <BaseButton
            class="session-item"
            :class="{ active: session === s.id }"
            :aria-current="session === s.id ? 'true' : undefined"
            :disabled="historyLoading || opening || sending || uploading"
            :data-session-id="s.id"
            @click="
              s.id === session
                ? (historyOpen = false)
                : act(() => openSession(s.id))
            "
          >
            <strong>{{ s.title }}</strong><small
              >{{ String(s.simulated_tools) === "true" ? "模拟业务工具 · " : ""
              }}{{ s.agent_name || s.agent_key }} ·
              {{
                s.last_run_status ? statusLabel(s.last_run_status) : "未运行"
              }}</small
            >
            <small>{{ time(s.updated_at) }}</small>
          </BaseButton>
        </div>
      </div>
      <p
        v-if="!historyLoading && !historyError && !sessions.length"
        class="hint"
      >
        {{
          sessionQuery
            ? "没有匹配的历史会话"
            : "尚无历史会话，发送第一条消息即可开始。"
        }}
      </p>
      <BaseButton
        v-if="hasMore"
        class="small"
        :disabled="historyLoading"
        @click="loadSessions(true)"
        >加载更多会话</BaseButton
      >
    </div></BaseDrawer
  >
  <BaseDrawer v-model="setupOpen" title="参与者与补充内容">
    <div class="form-stack chat-settings">
      <label>参与者 ID<input v-model="sender" placeholder="参与者标识" /></label
      ><label>参与者名称<input v-model="senderName" placeholder="选填" /></label
      ><label
        >本次补充 context<JsonEditor v-model="context" class="code" rows="8"
      /></label>
      <p class="hint">
        context 只需提供额外信息。留空或 {} 不会清除 PowerHarness
        已保存的会话记忆。更换参与者可模拟群聊。
      </p>
      <div v-if="session" class="hint mono">SESSION<br />{{ session }}</div>
      <p v-if="session" class="hint">继续使用此会话已固定的配置与记忆。</p>
      <RouterLink v-if="can('config.write')" to="/configs" class="text-link"
        >管理 Agent 配置 <AppIcon name="right" :size="14"
      /></RouterLink>
    </div>
    <template #footer
      ><BaseButton class="primary" @click="setupOpen = false"
        >完成</BaseButton
      ></template
    ></BaseDrawer
  >
  <div class="chat-layout">
    <section class="panel chat-pane">
      <div class="chat-header">
        <Teleport defer to="#mobile-workbench" :disabled="!mobile">
          <div class="chat-agent-select">
            <img src="/brand/iris-mark.png" alt="" /><label
              class="sr-only"
              for="chat-agent"
              >对话 Agent</label
            ><BaseSelect
              id="chat-agent"
              :title="mobile ? selected?.name : undefined"
              aria-label="对话 Agent"
              v-model="agent"
              :disabled="!!session || sending || opening"
            >
              <option v-if="mobile && !agent" value="" disabled>
                选择 Agent
              </option>
              <option v-for="a in agents" :value="a.config_key">
                {{ a.name }}
              </option>
              <option
                v-if="session && !agents.some((a) => a.config_key === agent)"
                :value="agent"
              >
                {{ agent }}
              </option>
            </BaseSelect>
          </div>
          <template v-if="mobile">
            <BaseButton
              class="icon-button"
              aria-label="历史会话"
              @click="showHistory"
              ><AppIcon name="history" :size="21"
            /></BaseButton>
            <BaseButton
              class="icon-button"
              aria-label="新会话"
              :disabled="opening || sending || uploading"
              @click="reset"
              ><AppIcon name="plus" :size="22"
            /></BaseButton>
            <BaseButton
              class="icon-button"
              aria-label="更多操作"
              aria-haspopup="dialog"
              :aria-expanded="optionsOpen"
              @click="optionsOpen = true"
              ><AppIcon name="more" :size="22"
            /></BaseButton>
          </template>
        </Teleport>
        <ChatOptions v-model="optionsOpen">
          <strong v-if="mobile">{{
            selected?.name || agent || "工作台"
          }}</strong>
          <label v-if="!trialSession" class="tool-mode">
            <input
              type="checkbox"
              v-model="simulateTools"
              :disabled="!!session || sending || opening"
            />
            模拟业务工具
          </label>
          <BaseButton
            v-if="!trialSession"
            class="small participant-button"
            aria-label="参与者与补充内容"
            @click="setupOpen = true"
            ><AppIcon name="adjustments" :size="16" /><span
              >参与者 · {{ senderName || sender }}</span
            ></BaseButton
          >
          <BaseButton
            class="small"
            @click="inspectorOpen = !inspectorOpen"
            :aria-expanded="inspectorOpen"
            ><AppIcon name="activity" />运行详情</BaseButton
          >
          <template #extra>
            <slot name="summary" />
            <AttachmentManager
              v-if="can('media.manage')"
              @removed="forgetFile"
            />
            <RouterLink
              v-if="agent && can('app.manage')"
              class="button"
              :to="{ path: '/api-debug', query: { agent } }"
              ><AppIcon name="code" />API 调试</RouterLink
            >
          </template>
        </ChatOptions>
        <span v-if="run" class="badge" :class="run.status">{{
          statusLabel(run.status)
        }}</span><span v-else-if="agent" class="badge">准备就绪</span>
      </div>
      <div
        v-if="mobile && !trialSession && !simulateTools && agent"
        class="live-note"
      >
        <AppIcon name="shield" :size="15" />工具可能写入真实业务数据
        <span v-if="run"> · {{ statusLabel(run.status) }}</span>
      </div>
      <div v-if="trialSession" class="mode-note" role="status">
        测试用例的会话仅供查看。请新建会话进行对话。
      </div>
      <div v-else-if="simulateTools" class="mode-note" role="status">
        业务工具暂停执行，等待手动填写结果。模型和知识库仍按配置调用，可能产生费用。{{
          session ? "切换方式请新建会话。" : ""
        }}
      </div>
      <div ref="history" class="chat-history">
        <p v-if="loadingAgents" role="status">正在读取 Agent…</p>
        <p v-else-if="opening" role="status">正在恢复会话、消息与运行记录…</p>
        <EmptyState
          v-else-if="!agent"
          icon="agent"
          title="暂无可用的 Agent"
          description="请先发布并启用一个 Agent，或联系管理员检查授权。"
        >
          <RouterLink
            class="text-link"
            v-if="can('config.write')"
            to="/configs?kind=agent"
            >管理 Agent</RouterLink
          >
        </EmptyState>
        <div v-else-if="!messages.length" class="chat-empty">
          <img class="welcome-mark" src="/brand/iris-mark.png" alt="" />
          <template v-if="mobile">
            <h2>{{ selected?.name || agent }}</h2>
            <p>有什么可以帮你的？</p>
            <div v-if="starters.length && !input" class="chat-starters">
              <BaseButton
                v-for="(question, i) in starters"
                :key="i"
                @click="startQuestion(question)"
              >
                {{ question }}<AppIcon name="external" :size="16" />
              </BaseButton>
            </div>
          </template>
          <h2 v-else>开始一段对话</h2>
          <p v-if="!mobile">
            选择 Agent，发送第一条消息。<br /><span v-if="!simulateTools"
              >工具将按配置执行，可能写入真实业务数据。需要手动模拟时，请在发送前勾选「模拟业务工具」。</span
            >
          </p>
        </div>
        <article
          v-for="(m, index) in messages"
          :key="index"
          class="message"
          :class="m.role"
        >
          <div class="avatar">
            <template v-if="m.role === 'user'">{{
              m.sender?.slice(0, 1)
            }}</template><img v-else src="/brand/iris-mark.png" alt="PowerHarness" />
          </div>
          <div class="message-body">
            <small
              >{{ m.role === "user" ? m.sender : "PowerHarness"
              }}<span v-if="m.status"> · {{ statusLabel(m.status) }}</span
              ><span v-if="m.unconfirmed"> · 未确认交付</span></small
            >
            <div class="bubble">
              <MarkdownReply
                v-if="m.role === 'assistant' && m.text"
                :text="replyText(m.text)"
              />
              <template v-else>{{ replyText(m.text) }}</template>
              <pre
                v-if="m.result !== undefined"
                class="detail-pre"
                data-testid="json-result"
                >{{ pretty(m.result) }}</pre>
              <div v-for="a in m.attachments" class="attachment-list">
                <AppIcon name="attachment" :size="14" /> {{ a.name }}
              </div>
            </div>
          </div>
        </article>
        <div
          v-if="
            run && ['queued', 'running'].includes(run.status) && !drafts[run.id]
          "
          class="loading"
        >
          <AppIcon name="refresh" />
          {{ run.status === "queued" ? "正在等待前序运行…" : "PowerHarness 正在处理…" }}
        </div>
        <div
          v-for="a in run?.actions?.filter((a: any) =>
            run.stop_reason === 'approval_required'
              ? a.status === 'awaiting_approval'
              : ['requested', 'executing', 'unknown'].includes(a.status),
          )"
          class="action-card"
        >
          <h3>待执行动作 · {{ a.tool_id }}</h3>
          <StatusBadge :status="a.status">{{
            statusLabel(a.status)
          }}</StatusBadge>
          <pre class="detail-pre">{{ pretty(a.arguments) }}</pre>
          <template v-if="a.status === 'awaiting_approval'">
            <div
              v-if="simulateTools && run.mode === 'tool_simulation'"
              class="toolbar"
            >
              <BaseButton :disabled="simulating" @click="simulate(a, 'reject')"
                >模拟拒绝</BaseButton
              >
              <BaseButton :disabled="simulating" @click="simulate(a, 'approve')"
                >模拟通过</BaseButton
              >
            </div>
            <p v-else class="hint">
              等待接入平台审批。体验台不能审批真实操作。联调请使用 API
              调试，或新建会话并勾选「模拟业务工具」。
            </p>
          </template>
          <template
            v-else-if="
              a.status === 'requested' &&
              simulateTools &&
              run.mode === 'tool_simulation'
            "
          >
            <label
              >模拟结果 JSON<textarea
                v-model="simOutputs[a.id]"
                rows="3"
                placeholder="{}"
              ></textarea>
            </label>
            <div class="toolbar">
              <BaseButton
                class="small primary"
                :disabled="simulating"
                @click="simulate(a, 'succeeded')"
                >模拟成功</BaseButton
              ><BaseButton
                class="small"
                :disabled="simulating"
                @click="simulate(a, 'failed')"
                >模拟失败</BaseButton
              ><BaseButton
                class="small"
                :disabled="simulating"
                @click="simulate(a, 'unknown')"
                >模拟未知</BaseButton
              >
            </div>
          </template>
          <p v-else-if="a.status === 'requested'" class="hint">
            {{
              a.execution_mode === "caller"
                ? "等待接入应用认领并回传真实结果。"
                : "正在等待工具执行。"
            }}
          </p>
          <p v-else class="hint">
            执行中或结果未知的操作须核实，不能重复执行。
          </p>
        </div>
        <div v-for="(text, id) in drafts" :key="id" class="message assistant">
          <div class="avatar">
            <img src="/brand/iris-mark.png" alt="PowerHarness" />
          </div>
          <div class="message-body" data-testid="streaming-reply">
            <small>PowerHarness · 正在生成…</small>
            <div class="bubble"><MarkdownReply :text="text" /></div>
          </div>
        </div>
      </div>
      <form v-if="!trialSession" class="composer" @submit.prevent="send()">
        <textarea
          ref="composer"
          v-model="input"
          :rows="mobile ? 1 : undefined"
          :enterkeyhint="mobile ? 'enter' : undefined"
          aria-label="消息内容"
          :readonly="sending"
          :disabled="opening || !agent"
          :placeholder="
            mobile ? '输入消息' : '输入消息，Enter 发送，Shift + Enter 换行'
          "
          @keydown.enter.exact="onEnter"
        ></textarea>
        <div v-if="attachments.length" class="attachment-list">
          <span v-for="a in attachments" :key="a.ref"
            ><img v-if="mobile && a.preview" :src="a.preview" alt="" /><AppIcon
              v-else
              name="attachment"
              :size="14"
            />
            {{ a.name }} </span
          ><BaseButton
            type="button"
            class="small"
            :disabled="uploading || sending"
            @click="clearAttachments"
            >清除</BaseButton
          >
        </div>
        <div class="composer-bottom">
          <div class="toolbar">
            <label v-if="can('media.manage')" class="button small attach-button"
              ><AppIcon
                v-if="mobile"
                :name="uploading ? 'refresh' : 'attachment'"
                :size="22" /><span :class="{ 'sr-only': mobile }">{{
                uploading ? "上传中…" : "添加附件"
              }}</span
              ><input
                type="file"
                accept="image/png,image/jpeg,image/webp,audio/wav,audio/ogg,audio/mpeg,text/plain"
                :class="{ 'sr-only': mobile }"
                :style="mobile ? undefined : { display: 'none' }"
                @change="upload"
                :disabled="uploading" /></label
            ><BaseButton
              type="button"
              class="small"
              v-if="
                run &&
                ['queued', 'running', 'needs_action'].includes(run.status)
              "
              @click="cancel"
              >取消运行</BaseButton
            >
          </div>
          <BaseButton
            class="primary small"
            :disabled="
              opening ||
              sending ||
              uploading ||
              !agent ||
              (!input.trim() && !attachments.length)
            "
            ><AppIcon
              v-if="mobile"
              :name="sending ? 'refresh' : 'up'"
              :size="22"
            /><span :class="{ 'sr-only': mobile }">{{
              sending ? "发送中…" : "发送"
            }}</span></BaseButton
          >
        </div>
      </form>
    </section>
    <BaseDrawer v-model="inspectorOpen" title="运行详情"
      ><div class="inspector">
        <h3>运行概况</h3>
        <dl class="kv">
          <dt>运行 ID</dt>
          <dd>{{ run?.id || "—" }}</dd>
          <dt>模型调用</dt>
          <dd>{{ run?.model_calls || 0 }} 次</dd>
          <dt>工具调用</dt>
          <dd>{{ run?.tool_calls || 0 }} 次</dd>
          <dt>停止原因</dt>
          <dd>{{ run?.stop_reason || "—" }}</dd>
        </dl>
        <hr class="divider" />
        <template v-if="run">
          <h3>执行过程</h3>
          <p v-if="traceError" class="hint">暂时无法加载执行事件</p>
          <ExecutionTimeline
            v-else
            :key="run.id"
            :events="events"
            :rounds="rounds"
            :status="run.status"
          />
        </template>
        <h3>已保存的会话记忆</h3>
        <pre class="detail-pre">{{ pretty(memory) }}</pre>
        <h3>
          模型调用轮次 <span class="badge">{{ rounds.length }}</span>
        </h3>
        <details v-for="r in rounds" :key="r.id">
          <summary class="hint">
            第 {{ r.round_no || "ASR" }} 轮 · {{ r.status }} ·
            {{ r.duration_ms || 0 }}ms
          </summary>
          <pre class="detail-pre">{{ pretty(r.request_snapshot) }}</pre>
          <pre class="detail-pre">{{ pretty(r.response_snapshot) }}</pre>
        </details>
        <RouterLink v-if="run" :to="'/runs?id=' + run.id" class="text-link"
          >查看完整运行记录<AppIcon name="right" :size="14"
        /></RouterLink></div
    ></BaseDrawer>
  </div>
</template>

<style scoped>
.history-row {
  display: flex;
  align-items: center;
  gap: 10px;
}
.history-row .session-item {
  min-width: 0;
  flex: 1;
}
</style>
