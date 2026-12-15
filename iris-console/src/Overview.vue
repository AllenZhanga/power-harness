<script lang="ts">
export type OverviewData = {
  sessions: number;
  runs: number;
  active_runs: number;
  model_calls: number;
  pending_actions: number;
  attention: {
    id: string;
    run_id: string;
    tool_id: string;
    agent_key: string;
    status: string;
  }[];
  config_statuses: { kind: string; published: number; total: number }[];
  run_statuses: { status: string; count: number }[];
  recent_runs: {
    id: string;
    agent_key: string;
    status: string;
    model_calls: number;
    tool_calls: number;
    created_at: string;
  }[];
};
</script>
<script setup lang="ts">
import { onMounted, ref, computed } from "vue";
import { can, canConfigure, api, act, statusLabel, time } from "./api";
const agentNames = ref<Record<string, string>>({});
const props = defineProps<{ data: OverviewData }>();
const metrics = {
  sessions: "托管会话",
  runs: "累计运行",
  active_runs: "处理中 / 等待",
  model_calls: "模型调用",
};
const status = ref("all");
async function load() {
  if (!can("config.read") || !can("history.read")) return;
  const configs = await api("/configs?kind=agent");
  agentNames.value = Object.fromEntries(
    configs.items
      .filter((x: any) => x.kind === "agent")
      .map((x: any) => [x.config_key, x.name]),
  );
}
const filtered = computed(
  () =>
    props.data.recent_runs?.filter(
      (r) => status.value === "all" || r.status === status.value,
    ) || [],
);
const kinds: Record<string, string> = {
  agent: "Agent",
  model: "模型",
  tool: "工具",
  skill: "Skill",
  policy: "策略",
  workspace: "平台默认",
};
onMounted(() => act(load));
</script>
<template>
  <div class="stats">
    <div v-for="(label, key) in metrics" :key="key" class="stat">
      <span>{{ label }}</span><strong>{{ data[key] }}</strong>
    </div>
  </div>
  <div class="operations-grid">
    <section class="panel">
      <div class="section-title">
        <h2>需要处理</h2>
        <StatusBadge status="needs_action"
          >{{ data.pending_actions || 0 }} 项动作</StatusBadge
        >
      </div>
      <div v-if="!can('history.read')" class="compact-empty">
        查看动作详情需要运行记录权限。
      </div>
      <div v-else-if="!data.attention?.length" class="compact-empty">
        暂无待处理动作。
      </div>
      <RouterLink
        v-for="a in can('history.read') ? data.attention : []"
        :key="a.id"
        :to="'/runs?id=' + a.run_id"
        class="attention-row"
        ><div>
          <strong>{{ a.tool_id }}</strong><small
            >{{ agentNames[a.agent_key] || a.agent_key }} ·
            {{ a.run_id.slice(0, 18) }}…</small
          >
        </div>
        <StatusBadge :status="a.status" /><AppIcon name="right"
      /></RouterLink>
    </section>
    <section class="panel">
      <div class="section-title">
        <h2>配置概况</h2>
        <RouterLink v-if="canConfigure()" to="/configs" class="text-link"
          >管理配置 <AppIcon name="right" :size="14"
        /></RouterLink>
      </div>
      <div class="config-summary">
        <component
          :is="canConfigure() ? 'RouterLink' : 'div'"
          v-for="c in data.config_statuses.filter((x) => kinds[x.kind])"
          :key="c.kind"
          :to="'/configs?kind=' + c.kind"
          ><span>{{ kinds[c.kind] || c.kind }}</span
          ><strong
            >{{ c.published }}<small> / {{ c.total }}</small></strong
          ><small>已发布</small></component
        >
      </div>
    </section>
  </div>
  <section v-if="can('history.read')" class="panel">
    <div class="section-title">
      <h2>
        最近运行 <small class="muted">{{ filtered.length }} 条</small>
      </h2>
      <div class="toolbar">
        <BaseSelect v-model="status" aria-label="运行状态筛选">
          <option value="all">全部状态</option>
          <option v-for="s in data.run_statuses" :value="s.status">
            {{ statusLabel(s.status) }} ({{ s.count }})
          </option></BaseSelect
        ><RouterLink to="/runs" class="text-link"
          >全部记录 <AppIcon name="right" :size="14"
        /></RouterLink>
      </div>
    </div>
    <EmptyState
      v-if="!filtered.length"
      title="暂无符合条件的运行"
      description="新的运行将在这里显示，也可切换状态筛选。"
    />
    <div v-else class="table-scroll">
      <table>
        <thead>
          <tr>
            <th>运行 ID</th>
            <th>Agent</th>
            <th>状态</th>
            <th>模型 / 工具</th>
            <th>创建时间</th>
            <th></th>
          </tr>
        </thead>
        <tbody>
          <tr v-for="r in filtered" :key="r.id">
            <td>
              <RouterLink :to="'/runs?id=' + r.id" class="mono"
                >{{ r.id.slice(0, 19) }}…</RouterLink
              >
            </td>
            <td>{{ agentNames[r.agent_key] || r.agent_key }}</td>
            <td><StatusBadge :status="r.status" /></td>
            <td>{{ r.model_calls }} / {{ r.tool_calls }}</td>
            <td class="muted">{{ time(r.created_at) }}</td>
            <td>
              <RouterLink :to="'/runs?id=' + r.id" class="text-link"
                >查看 →</RouterLink
              >
            </td>
          </tr>
        </tbody>
      </table>
    </div>
  </section>
</template>
