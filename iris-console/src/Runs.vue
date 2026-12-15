<script setup lang="ts">
import ExecutionTimeline from "./components/ExecutionTimeline.vue";
import { runEvents } from "./run-events";
import { nextTick } from "vue";
import { useSubmission } from "./submission";
import { confirmAction } from "./dialogs";
import { ref, computed, watch, onMounted, onUnmounted } from "vue";
import { useRoute, useRouter } from "vue-router";
import {
  can,
  canDebug,
  api,
  act,
  pretty,
  statusLabel,
  time,
  notice,
} from "./api";
const { busy, submit } = useSubmission();
const agentNames = ref<Record<string, string>>({});
const agentName = (key: string) => agentNames.value[key] || key;
const taskLabels: Record<string, string> = {
  active: "进行中",
  paused: "已暂停",
  needs_input: "待补充",
  completed: "已完成",
  cancelled: "已取消",
};
const tasks = computed<any[]>(() =>
  Object.values(selected.value?.working_state?.tasks || {}),
);
const taskEvents = computed(() =>
  events.value.filter((e) => e.event_type.startsWith("task.")),
);
function replyText(value: unknown): string {
  if (typeof value === "string") return value;
  if (Array.isArray(value))
    return value
      .map((part) =>
        part.type === "text"
          ? part.text
          : `[${part.type}: ${part.resource_ref}]`,
      )
      .join("\n");
  return "";
}
const route = useRoute(),
  items = ref<any[]>([]),
  selected = ref<any>(null),
  rounds = ref<any[]>([]),
  events = ref<any[]>([]),
  tab = ref("timeline"),
  timer = ref<any>();
const router = useRouter();
function close() {
  if (window.history.state?.back === "/runs") router.back();
  else router.replace({ path: "/runs" });
}
const drawer = computed({ get: () => !!route.query.id, set: close });
const reconciling = computed({
  get: () => !!reconciliation.value,
  set: () => {
    reconciliation.value = null;
  },
});
watch(
  () => route.query.id,
  (id) => {
    if (route.path !== "/runs") return;
    selected.value = null;
    tab.value = "timeline";
    reconciliation.value = null;
    if (typeof id === "string") act(() => choose(id));
  },
);
async function load() {
  items.value = (await api("/runs")).items;
}
async function choose(id: string) {
  const [detail, model, trace] = await Promise.all([
    api("/runs/" + id),
    api(`/runs/${id}/rounds`),
    runEvents(id),
  ]);
  if (route.query.id !== id) return;
  selected.value = detail;
  rounds.value = model.items;
  events.value = trace;
}
async function inspect(target: string, id?: string) {
  tab.value = target;
  await nextTick();
  const detail =
    document.getElementById("run-" + target + "-" + id) ||
    document.querySelector(".run-section");
  if (detail instanceof HTMLDetailsElement) detail.open = true;
  detail?.scrollIntoView({ block: "start" });
}
async function cancel() {
  if (
    !(await confirmAction(
      "取消运行？",
      "将停止后续处理。已经执行的业务操作不会撤销。",
      "确认取消",
    ))
  )
    return;
  await submit(async () => {
    await api(`/runs/${selected.value.id}/cancel`, "POST");
    await choose(selected.value.id);
    await load();
    notice.value = "已停止后续执行，既有业务操作仍需按结果核实";
  });
}
const reconciliation = ref<any>(null),
  evidence = ref(""),
  actualOutput = ref("{}"),
  reconciliationStatus = ref("succeeded");
function openReconciliation(a: any, status: string) {
  reconciliation.value = a;
  reconciliationStatus.value = status;
  evidence.value = "";
  actualOutput.value = "{}";
}
async function reconcile() {
  const a = reconciliation.value;
  if (!a || !evidence.value.trim()) return;
  const status = reconciliationStatus.value;
  await submit(async () => {
    await api(`/actions/${a.id}/reconcile`, "POST", {
      status,
      expected_action_version: a.version,
      evidence: evidence.value.trim(),
      output: JSON.parse(actualOutput.value),
    });
    await choose(selected.value.id);
    reconciliation.value = null;
    notice.value = "已记录核实证据";
  });
}
async function replay() {
  await submit(async () => {
    const r = await api(`/runs/${selected.value.id}/replays`, "POST", {});
    notice.value = `已创建记录回放：${r.id}`;
  });
}
let disposed = false;
onMounted(() =>
  act(async () => {
    const configs = can("config.read") ? await api("/configs") : { items: [] };
    agentNames.value = Object.fromEntries(
      configs.items
        .filter((x: any) => x.kind === "agent")
        .map((x: any) => [x.config_key, x.name]),
    );
    await load();
    if (route.query.id) await choose(String(route.query.id));
    if (disposed) return;
    timer.value = setInterval(() => {
      load().catch(() => {});
      if (
        selected.value &&
        ["queued", "running", "needs_action"].includes(selected.value.status)
      )
        choose(selected.value.id).catch(() => {});
    }, 2500);
  }),
);
onUnmounted(() => {
  disposed = true;
  clearInterval(timer.value);
});
function modeLabel(mode: string) {
  if (mode === "tool_simulation") return "模拟业务工具";
  if (mode === "test") return "测试用例";
  if (mode === "live") return "按配置执行";
  return "旧版记录";
}
</script>
<template>
  <PageHeader
    eyebrow="RUNTIME OBSERVABILITY"
    title="运行记录"
    description="查看真实模型输入、工具结果、预算与停止原因。记录不包含模型隐藏推理。"
    ><template #actions
      ><BaseButton @click="act(load)"
        ><AppIcon name="refresh" />刷新记录</BaseButton
      ></template
    ></PageHeader
  >
  <section class="panel resource-list">
    <div v-if="!items.length" class="empty">
      <AppIcon name="runs" :size="28" />
      <h3>尚无运行记录</h3>
      <p>发送消息后，可在这里查看回复与执行证据。</p>
      <RouterLink v-if="canDebug()" to="/" class="button"
        >前往工作台<AppIcon name="right" :size="16"
      /></RouterLink>
    </div>
    <ResourceRow
      v-for="r in items"
      :key="r.id"
      icon="runs"
      :title="agentName(r.agent_key)"
      :subtitle="modeLabel(r.mode) + ' · ' + r.id"
      :summary="
        time(r.created_at) +
        ' · ' +
        r.model_calls +
        ' 轮模型 / ' +
        r.tool_calls +
        ' 次工具'
      "
      @click="router.push({ query: { id: r.id } })"
      ><StatusBadge :status="r.status"
    /></ResourceRow>
  </section>
  <BaseDrawer v-model="drawer" :busy="busy" title="运行详情" wide>
    <template v-if="selected"
      ><div class="editor-top">
        <div>
          <span class="eyebrow">RUN DETAIL</span>
          <h2 style="margin-top: 8px">{{ agentName(selected.agent_key) }}</h2>
          <small class="mono">{{ selected.id }}</small>
        </div>
        <StatusBadge :status="selected.status">{{
          statusLabel(selected.status)
        }}</StatusBadge>
      </div>
      <div class="toolbar">
        <BaseButton
          v-if="
            can('history.manage') &&
            ['queued', 'running', 'needs_action'].includes(selected.status)
          "
          class="small danger"
          :disabled="busy"
          @click="cancel"
          >取消运行</BaseButton
        ><BaseButton
          v-if="can('history.manage') && can('test.manage')"
          class="small"
          :disabled="busy"
          @click="replay"
          >记录回放</BaseButton
        >
      </div>
      <dl class="kv">
        <dt>执行方式</dt>
        <dd>{{ modeLabel(selected.mode) }}</dd>
        <dt>会话</dt>
        <dd>{{ selected.session_id }}</dd>
        <dt>模型 / 工具</dt>
        <dd>{{ selected.model_calls }} / {{ selected.tool_calls }}</dd>
        <dt>配置版本</dt>
        <dd>
          {{ selected.snapshot?.config?.agent?._version_id || "尚未激活" }}
        </dd>
        <dt>停止原因</dt>
        <dd>{{ selected.stop_reason || "—" }}</dd>
      </dl>
      <div class="tabs">
        <BaseButton
          v-for="[id, label] in [
            ['timeline', '执行过程'],
            ['output', '结果'],
            ['rounds', '模型轮次'],
            ['actions', '动作'],
            ['events', '事件'],
            ['tasks', '任务'],
            ['memory', '记忆'],
          ]"
          :class="{ active: tab === id }"
          @click="tab = id"
          >{{ label }}</BaseButton
        >
      </div>
      <ExecutionTimeline
        v-if="tab === 'timeline'"
        :key="selected.id"
        :events="events"
        :rounds="rounds"
        :status="selected.status"
        links
        @inspect="inspect"
      />
      <div class="run-section"></div>
      <section v-if="tab === 'output'" class="form-stack">
        <div>
          <h3>文字回复</h3>
          <p class="run-reply">
            {{ replyText(selected.output?.reply) || "暂无文字回复" }}
          </p>
        </div>
        <div v-if="selected.output?.result !== undefined">
          <h3>业务结果</h3>
          <pre class="detail-pre">{{ pretty(selected.output.result) }}</pre>
        </div>
        <details>
          <summary>完整返回 JSON</summary>
          <pre class="detail-pre">{{ pretty(selected.output) }}</pre>
        </details>
      </section>
      <div v-if="tab === 'rounds'">
        <details
          v-for="r in rounds"
          :key="r.id"
          :id="'run-rounds-' + r.id"
          open
        >
          <summary class="hint">
            第 {{ r.round_no || "ASR" }} 轮 · {{ r.status }} ·
            {{ r.duration_ms || 0 }}ms
          </summary>
          <h3 style="margin: 15px 0 8px">实际输入</h3>
          <pre class="detail-pre">{{ pretty(r.request_snapshot) }}</pre>
          <h3>模型响应</h3>
          <pre class="detail-pre">{{
            pretty(r.response_snapshot || r.error)
          }}</pre>
        </details>
      </div>
      <div v-if="tab === 'actions'">
        <div
          v-for="a in selected.actions"
          :id="'run-actions-' + a.id"
          class="action-card"
        >
          <h3>
            {{ a.tool_id }}
            <StatusBadge :status="a.status">{{
              statusLabel(a.status)
            }}</StatusBadge>
          </h3>
          <pre class="detail-pre">{{ pretty(a) }}</pre>
          <div
            v-if="
              can('history.manage') &&
              ['unknown', 'executing'].includes(a.status)
            "
            class="toolbar"
          >
            <BaseButton
              class="small"
              @click="openReconciliation(a, 'succeeded')"
              >核实为成功</BaseButton
            ><BaseButton class="small" @click="openReconciliation(a, 'failed')"
              >核实为失败</BaseButton
            >
          </div>
        </div>
        <BaseModal v-model="reconciling" :busy="busy" title="记录实际核实结果">
          <form
            v-if="reconciliation"
            class="form-stack"
            @submit.prevent="reconcile"
          >
            <p class="hint">
              动作 {{ reconciliation.id }} ·
              {{ reconciliationStatus === "succeeded" ? "成功" : "失败" }}
            </p>
            <label
              >核实证据<textarea
                v-model="evidence"
                required
                rows="3"
                placeholder="填写实际核实途径、业务凭证与结果"
              /></label
            ><label
              >实际输出 JSON<JsonEditor v-model="actualOutput" rows="5"
            /></label>
            <div class="toolbar">
              <BaseButton class="primary" :disabled="busy"
                >提交核实结果</BaseButton
              ><BaseButton
                type="button"
                :disabled="busy"
                @click="reconciliation = null"
                >取消</BaseButton
              >
            </div>
          </form></BaseModal
        >
        <div v-if="!selected.actions.length" class="empty">
          <p>本次没有业务动作</p>
        </div>
      </div>
      <div v-if="tab === 'events'">
        <div
          v-for="e in events"
          :id="'run-events-' + e.event_seq"
          style="border-bottom: 1px solid var(--line); padding: 12px 0"
        >
          <strong class="mono">{{ e.event_type }}</strong><small
            class="muted"
            style="float: right"
            >#{{ e.event_seq }}</small
          >
          <pre class="detail-pre">{{ pretty(e.payload) }}</pre>
        </div>
      </div>
      <section v-if="tab === 'tasks'" class="form-stack">
        <h3>会话当前任务</h3>
        <p class="hint">
          任务由模型按需记录。业务执行结果和回执请查看「动作」。
        </p>
        <article
          class="action-card"
          v-if="
            selected.checkpoint?.guardrail || selected.checkpoint?.correction
          "
        >
          <strong>回复审核与纠正</strong>
          <p v-if="selected.checkpoint.correction">
            已请求一次只读修正 · {{ selected.checkpoint.correction.message }}
          </p>
          <pre class="detail-pre">{{
            pretty({
              review: selected.checkpoint.guardrail,
            })
          }}</pre>
        </article>
        <div v-if="!tasks.length" class="empty">暂无任务记录</div>
        <article v-for="task in tasks" :key="task.task_id" class="action-card">
          <strong>{{ task.goal }}</strong>
          <dl class="kv">
            <dt>状态</dt>
            <dd>
              {{ taskLabels[task.status] || task.status }} · v{{ task.version }}
            </dd>
            <dt>参与者</dt>
            <dd>{{ task.subject }}</dd>
            <template v-if="task.known"
              ><dt>已知条件</dt>
              <dd>{{ pretty(task.known) }}</dd>
              <dt>待核实与来源</dt>
              <dd>{{ pretty(task.needed) }}</dd></template
            >
            <template v-if="task.constraints"
              ><dt>约束</dt>
              <dd>{{ task.constraints }}</dd></template
            >
            <template v-if="task.missing"
              ><dt>待补信息</dt>
              <dd>{{ task.missing }}</dd></template
            >
            <template v-if="task.next_step"
              ><dt>下一步</dt>
              <dd>{{ task.next_step }}</dd></template
            >
            <dt>任务编号</dt>
            <dd>{{ task.task_id }}</dd>
          </dl>
        </article>
        <h3 v-if="taskEvents.length">本次运行的任务变化</h3>
        <div v-for="event in taskEvents" :key="event.event_seq">
          <span class="muted"
            >#{{ event.event_seq }} · {{ event.payload.task_id }} · v{{
              event.payload.version
            }}</span
          >
          <p>{{ taskLabels[event.payload.status] || event.payload.status }}</p>
        </div>
      </section>
      <h3 v-if="tab === 'memory'">会话当前记忆</h3>
      <pre v-if="tab === 'memory'" class="detail-pre">{{
        pretty(selected.working_state?.facts || {})
      }}</pre>
    </template>
    <p v-else class="hint">正在读取运行记录…</p>
  </BaseDrawer>
</template>
