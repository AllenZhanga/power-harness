<script setup lang="ts">
import { mobile } from "./viewport";
import { onMounted, ref } from "vue";
import { can, canDebug, api } from "./api";
import Overview, { type OverviewData } from "./Overview.vue";
import Playground from "./Playground.vue";

const summary = ref<OverviewData>();
const expanded = ref(false);
const failed = ref(false);
let revision = 0;
async function refresh() {
  if (!can("overview.read")) return;
  const current = ++revision;
  try {
    const data = await api("/overview");
    if (revision === current) {
      summary.value = data;
      failed.value = false;
    }
  } catch {
    if (revision === current) failed.value = true;
  }
}
onMounted(refresh);
</script>
<template>
  <div v-if="canDebug()" class="workbench" :class="{ 'mobile-chat': mobile }">
    <Playground @run-change="refresh">
      <template v-if="can('overview.read')" #summary>
        <button v-if="failed" class="summary-strip" @click="refresh">
          暂时无法读取运行概况，点击重试 <AppIcon name="refresh" />
        </button>
        <button
          v-else
          class="summary-strip"
          aria-haspopup="dialog"
          @click="
            expanded = true;
            refresh();
          "
        >
          <span><AppIcon name="activity" />运行概况</span>
          <span class="metric"
            >累计运行 <strong>{{ summary?.runs ?? "—" }}</strong></span
          >
          <span class="metric"
            >进行中 <strong>{{ summary?.active_runs ?? "—" }}</strong></span
          >
          <span class="metric"
            >模型调用 <strong>{{ summary?.model_calls ?? "—" }}</strong></span
          >
          <span :class="{ pending: summary?.pending_actions }"
            >待处理动作
            <strong>{{ summary?.pending_actions ?? "—" }}</strong></span
          >
          <span class="inspect"
            >最近运行 <AppIcon name="next" :size="16"
          /></span>
        </button>
        <BaseDrawer v-model="expanded" title="运行概况" wide>
          <Overview v-if="summary" :data="summary" />
        </BaseDrawer>
      </template>
    </Playground>
  </div>
  <template v-else>
    <PageHeader eyebrow="WORKSPACE" title="工作台">
      <template v-if="can('overview.read')" #actions>
        <BaseButton @click="refresh"><AppIcon name="refresh" />刷新</BaseButton>
      </template>
    </PageHeader>
    <p v-if="can('history.manage')" class="hint">
      调试需要读取 Agent 配置和运行历史，请联系管理员检查权限。
    </p>
    <p v-if="failed" role="alert" class="error">
      运行概况加载失败，请刷新重试。
    </p>
    <Overview v-else-if="summary" :data="summary" />
  </template>
</template>
<style scoped>
.workbench {
  display: flex;
  flex-direction: column;
  height: calc(100dvh - 110px);
  min-height: 480px;
  gap: 16px;
}
.workbench.mobile-chat {
  height: 100%;
  min-height: 0;
  gap: 0;
}
.summary-strip {
  flex-shrink: 0;
  justify-content: space-between;
  gap: 12px;
  padding: 16px 20px;
  font-size: 13px;
  color: var(--muted);
  font-weight: 400;
  border-radius: var(--radius-card);
  font-variant-numeric: tabular-nums;
}
.summary-strip span {
  display: inline-flex;
  align-items: center;
  gap: 8px;
}
.summary-strip span:first-child,
.summary-strip strong {
  color: var(--ink);
  font-weight: 600;
}
.summary-strip strong {
  font-size: 16px;
}
.summary-strip :is(svg, .inspect) {
  color: var(--brand);
}
.summary-strip .pending strong {
  color: var(--color-warning);
}
@media (max-width: 820px) {
  .summary-strip .metric {
    display: none;
  }
}
@media (max-width: 640px), (max-height: 760px) {
  .workbench {
    height: calc(100dvh - 88px);
    gap: 10px;
  }
  .summary-strip {
    padding: 9px 12px;
    gap: 4px;
    font-size: 12px;
  }
  .summary-strip span {
    gap: 4px;
  }
  .summary-strip strong {
    font-size: 14px;
  }
}
@media (max-width: 360px) {
  .summary-strip span:first-child svg {
    display: none;
  }
}
</style>
