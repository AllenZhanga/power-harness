<script setup lang="ts">
import { computed, ref } from "vue";
import { statusLabel, time } from "../api";
import type { RunEvent } from "../run-events";
type Detail = "rounds" | "actions" | "tasks" | "memory" | "events" | "output";
interface Round {
  id: string;
  call_type: string;
  status: string;
  round_no: number;
  duration_ms?: number;
  usage?: {
    total_tokens?: number;
    prompt_tokens?: number;
    completion_tokens?: number;
  };
  request_snapshot?: {
    context_usage?: {
      history: string;
      budget: number;
      message_chars: number;
      tool_chars: number;
      selected_facts?: number;
      omitted_facts?: number;
      compacted_history?: number;
    };
  };
  response_snapshot?: { tool_calls?: { function: { name: string } }[] };
}
const props = defineProps<{
  events: RunEvent[];
  rounds: Round[];
  status: string;
  links?: boolean;
}>();
defineEmits<{ inspect: [tab: Detail, id?: string] }>();
const filter = ref("全部");
const labels: Record<string, string> = {
  "run.accepted": "请求已接收",
  "run.started": "开始执行",
  "run.stopped": "运行结束",
  "run.cancelled": "运行取消",
  "run.needs_action": "等待外部处理",
  "reply.generated": "生成回复",
  "response.correction": "请求只读修正",
  "response.rejected": "回复未通过",
  "tool.rejected": "调用被拒绝",
  "guardrail.reviewed": "交付核验",
  "action.awaiting_approval": "等待调用方审批",
  "action.decision": "审批结果",
  "action.requested": "请求工具",
  "action.claimed": "调用方已领取",
  "action.succeeded": "工具成功",
  "action.failed": "工具失败",
  "action.unknown": "结果待核实",
  "action.reconciled": "核实动作",
  "action.late_result": "收到延迟结果",
  "task.updated": "更新任务",
  "memory.updated": "更新记忆",
  "context.read": "回读上下文",
  "simulation.result": "模拟回执",
};
const source: Record<string, string> = {
  message: "原话",
  tool: "查询",
  derived: "推断",
};
function tokens(r: Round) {
  const u = r.usage;
  return (
    u?.total_tokens ??
    (u?.prompt_tokens != null && u.completion_tokens != null
      ? u.prompt_tokens + u.completion_tokens
      : null)
  );
}
const usage = computed(() =>
  props.rounds.length && props.rounds.every((r) => tokens(r) != null)
    ? props.rounds.reduce((n, r) => n + (tokens(r) ?? 0), 0).toLocaleString()
    : "—",
);
const rows = computed(() => {
  const models = new Map(props.rounds.map((r) => [r.id, r]));
  const tools = new Map<string, string>();
  const started = new Set(
    props.events
      .filter((e) => e.event_type === "model.started")
      .map((e) => e.payload.call_id),
  );
  return props.events.flatMap((e) => {
    const type = e.event_type,
      p = e.payload || {};
    if (type === "model.completed" && started.has(p.call_id)) return [];
    const round = type.startsWith("model.") ? models.get(p.call_id) : undefined;
    let group = "运行",
      title = labels[type] || type,
      info = "",
      target: Detail = "events",
      id: string | undefined;
    let issue = [
      "action.failed",
      "action.unknown",
      "response.correction",
      "response.rejected",
      "tool.rejected",
      "run.cancelled",
    ].includes(type);
    if (type.startsWith("model.")) {
      group = "模型";
      target = "rounds";
      id = p.call_id;
      title =
        "第 " +
        (round?.round_no ?? p.round ?? "—") +
        " 轮 · " +
        (round?.call_type === "guardrail" ? "交付审核" : "模型调用");
      const calls = round?.response_snapshot?.tool_calls
        ?.map((c) => c.function.name)
        .join("、");
      info = [
        round && statusLabel(round.status),
        round?.duration_ms != null ? round.duration_ms + " ms" : "",
        round && tokens(round) != null ? tokens(round) + " tokens" : "",
        calls ? "请求 " + calls : "",
      ]
        .filter(Boolean)
        .join(" · ");
      issue = round?.status === "failed";
    } else if (type === "skill.loaded") {
      group = "Skill";
      title = (p.path ? "读取资料 · " : "加载方法 · ") + p.name;
      info = [
        p.path,
        p.offset != null ? "偏移 " + p.offset : "",
        p.next_offset != null ? "下一页 " + p.next_offset : "",
        p.version_id,
      ]
        .filter(Boolean)
        .join(" · ");
    } else if (
      type.startsWith("action.") ||
      type === "tool.rejected" ||
      type === "simulation.result"
    ) {
      group = "工具";
      if (p.action_id) {
        target = "actions";
        id = p.action_id;
      }
      if (p.action_id && p.tool) tools.set(p.action_id, p.tool);
      const tool = p.tool || tools.get(p.action_id);
      if (tool) title += " · " + tool;
      info = [
        p.approval?.decision === "approve"
          ? "已通过"
          : p.approval?.decision === "reject"
            ? "已拒绝"
            : p.approval?.decision === "expired"
              ? "已过期"
              : "",
        p.approval?.operator_id,
        p.code || p.output?.error?.code,
        p.kind,
        p.applied ? "模拟写入生效" : "",
        p.action_id,
      ]
        .filter(Boolean)
        .join(" · ");
    } else if (type.startsWith("task.")) {
      group = "状态";
      target = "tasks";
      info = [
        p.subject,
        p.status === "active"
          ? "进行中"
          : p.status === "paused"
            ? "已暂停"
            : statusLabel(p.status),
        p.version ? "v" + p.version : "",
        p.task_id,
      ]
        .filter(Boolean)
        .join(" · ");
    } else if (type === "memory.updated") {
      group = "状态";
      target = "memory";
      info =
        p.changes
          ?.map((v: any) =>
            [
              v.subject,
              v.key,
              v.operation === "forget" ? "撤回" : source[v.source] || "更新",
              "v" + v.version,
            ].join(" / "),
          )
          .join("，") || p.applied_count + " 项";
    } else if (type === "context.read") {
      group = "状态";
      info = p.tool;
    } else if (type.startsWith("response.") || type.startsWith("guardrail.")) {
      group = "核验";
      info = [p.decision, p.claim, p.code].filter(Boolean).join(" · ");
      if (p.decision && p.decision !== "allow") issue = true;
    } else if (type === "run.stopped" || type === "reply.generated") {
      target = "output";
      info = p.code || statusLabel(p.status) || "";
      issue = Boolean(p.code) || ["failed", "limit_reached"].includes(p.status);
    }
    return [
      {
        e,
        group,
        title,
        info,
        issue,
        target,
        id,
        context: round?.request_snapshot?.context_usage,
      },
    ];
  });
});
const filters = computed(() => [
  "全部",
  ...new Set(rows.value.map((r) => r.group)),
  "异常",
]);
const visible = computed(() =>
  rows.value.filter(
    (r) =>
      filter.value === "全部" ||
      (filter.value === "异常" ? r.issue : r.group === filter.value),
  ),
);
const issues = computed(() => rows.value.filter((r) => r.issue).length);
</script>

<template>
  <section class="timeline" aria-label="执行过程">
    <div class="metrics">
      <div>
        <strong>{{ rounds.length }}</strong>模型轮次
      </div>
      <div>
        <strong>{{ usage }}</strong>总 tokens
      </div>
      <div>
        <strong>{{
          rows.filter((r) => r.group === "Skill").length
        }}</strong>Skill 加载
      </div>
      <div>
        <strong :class="{ warn: issues }">{{ issues }}</strong>异常与修正
      </div>
    </div>
    <p
      class="waiting"
      role="status"
      v-if="['running', 'queued', 'needs_action'].includes(status)"
    >
      {{
        status === "needs_action"
          ? "等待审批、执行或核实动作"
          : "运行中，自动更新执行记录"
      }}
    </p>
    <nav aria-label="筛选执行事件">
      <button
        type="button"
        v-for="key in filters"
        :key="key"
        :aria-pressed="key === filter"
        @click="filter = key"
      >
        {{ key }}
      </button>
    </nav>
    <p v-if="!visible.length" class="hint">
      {{ filter === "异常" ? "未记录异常或修正" : "暂无匹配的执行事件" }}
    </p>
    <ol>
      <li
        v-for="row in visible"
        :key="row.e.event_seq"
        :class="{ issue: row.issue, model: row.group === '模型' }"
      >
        <header>
          <strong>{{ row.title }}</strong><time>{{
            time(row.e.created_at).split(" ").pop()
          }}</time>
        </header>
        <p v-if="row.info">{{ row.info }}</p>
        <div class="context" v-if="row.context">
          <meter
            :value="row.context.message_chars + row.context.tool_chars"
            :max="row.context.budget"
            min="0"
            aria-label="输入字符预算用量"
          />
          <span
            >输入 {{ row.context.message_chars + row.context.tool_chars }} /
            {{ row.context.budget }} 字符，含工具定义
            {{ row.context.tool_chars }}</span
          >
          <span v-if="row.context.selected_facts != null"
            >记忆 {{ row.context.selected_facts }} 项，省略
            {{ row.context.omitted_facts }} 项</span
          >
          <span v-if="row.context.history !== 'none'">{{
            row.context.history === "references"
              ? "历史转为引用 " + row.context.compacted_history + " 条"
              : "历史已压缩"
          }}</span>
        </div>
        <button
          v-if="links"
          type="button"
          class="jump"
          @click="
            $emit('inspect', row.target, row.id || String(row.e.event_seq))
          "
        >
          #{{ row.e.event_seq }} · 查看详情 →
        </button>
      </li>
    </ol>
  </section>
</template>
<style scoped>
.timeline {
  container-type: inline-size;
  color: var(--ink);
  font-size: 13px;
  min-width: 0;
}
.metrics {
  display: grid;
  grid-template-columns: repeat(4, minmax(0, 1fr));
  gap: 12px;
  background: var(--color-page);
  border: 1px solid var(--line);
  border-radius: 8px;
  padding: 14px;
  color: var(--muted);
  font-size: 12px;
}
.metrics strong {
  display: block;
  font-size: 19px;
  font-weight: 600;
  color: var(--ink);
  font-variant-numeric: tabular-nums;
}
.metrics .warn,
.issue header strong,
.waiting {
  color: var(--color-warning);
}
nav {
  display: flex;
  gap: 4px;
  flex-wrap: wrap;
  margin: 16px 0;
}
.timeline button {
  border: 0;
  background: transparent;
  color: var(--muted);
  cursor: pointer;
  padding: 5px 9px;
  border-radius: 5px;
  font-size: 12px;
  min-height: 0;
  height: auto;
}
.timeline button[aria-pressed="true"],
.timeline button:hover {
  background: var(--accent);
  color: var(--brand);
}
ol {
  margin: 0;
  padding: 0 0 0 6px;
  list-style: none;
}
li {
  position: relative;
  padding: 0 0 19px 18px;
  border-left: 1px solid var(--line);
  overflow-wrap: anywhere;
}
li:last-child {
  border-color: transparent;
}
li::before {
  content: "";
  position: absolute;
  left: -5px;
  top: 6px;
  width: 9px;
  height: 9px;
  background: #98a2b3;
  border-radius: 50%;
  box-shadow: 0 0 0 3px white;
}
li.model::before {
  background: var(--brand);
}
li.issue::before {
  background: var(--color-warning);
}
header {
  display: flex;
  justify-content: space-between;
  align-items: baseline;
  gap: 6px;
}
time,
p,
.context {
  font-size: 12px;
  line-height: 1.65;
  color: var(--muted);
  margin: 3px 0;
}
.context {
  display: flex;
  flex-wrap: wrap;
  gap: 2px 12px;
  align-items: center;
}
meter {
  width: 76px;
  height: 10px;
}
.timeline .jump {
  color: var(--brand);
  padding: 2px 0;
}
@container (max-width:440px) {
  .metrics {
    grid-template-columns: repeat(2, 1fr);
  }
}
</style>
