<script setup lang="ts">
import { computed, ref, onUnmounted, watch } from "vue";
import { api, act, can, statusLabel } from "../../api";

const props = defineProps<{ skill: any; version: any; items: any[] }>();
const cases = computed(() => Object.keys(props.version.document.tests || {}));
const reference = computed(
  () => props.skill.config_key + "@" + props.version.version_key,
);
const agents = computed(() =>
  props.items.filter(
    (item) =>
      item.kind === "agent" &&
      item.status === "active" &&
      item.published_document?.skills?.some(
        (ref: string) =>
          ref === reference.value ||
          (ref === props.skill.config_key &&
            props.version.id === props.skill.published_version_id),
      ),
  ),
);
const agent = ref(agents.value[0]?.config_key || "");
const scenario = ref(cases.value[0]);
const trial = ref<any>();
const pending = ref(false);
let disposed = false;
let timer: ReturnType<typeof setTimeout>;
onUnmounted(() => {
  disposed = true;
  clearTimeout(timer);
});
watch([agent, scenario], () => (trial.value = null));
async function follow(row: any) {
  if (disposed) return;
  trial.value = row;
  pending.value = ["running", "queued"].includes(row.status);
  if (pending.value)
    timer = setTimeout(
      () =>
        act(async () => {
          try {
            await follow(await api("/test-executions/" + row.id));
          } catch (error) {
            pending.value = false;
            throw error;
          }
        }),
      1200,
    );
}
async function run() {
  if (pending.value) return;
  pending.value = true;
  trial.value = null;
  await act(async () => {
    try {
      await follow(
        await api("/test-executions", "POST", {
          mode: "simulation",
          skill_case: {
            agent: agent.value,
            skill: reference.value,
            case: scenario.value,
          },
        }),
      );
    } catch (error) {
      pending.value = false;
      throw error;
    }
  });
}
</script>
<template>
  <section
    v-if="can('test.manage') && cases.length"
    class="form-stack panel skill-trials"
  >
    <div class="section-title">
      <h3>Skill 试跑</h3>
      <span class="hint">{{ cases.length }} 个随包用例</span>
    </div>
    <p v-if="!agents.length" class="hint">
      先将此版本绑定到已发布的 Agent，并启用所需工具。
    </p>
    <template v-else>
      <div class="form-grid">
        <label
          >执行 Agent<select v-model="agent" :disabled="pending">
            <option v-for="a in agents" :key="a.id" :value="a.config_key">
              {{ a.name }}
            </option>
          </select></label
        >
        <label
          >随包用例<select v-model="scenario" :disabled="pending">
            <option v-for="key in cases" :key="key">{{ key }}</option>
          </select></label
        >
      </div>
      <p class="hint">
        使用所选 Agent
        的模型和知识库，可能产生调用费用。业务工具仅返回模拟结果。
      </p>
      <div class="toolbar">
        <BaseButton
          class="primary small"
          :disabled="pending || !agent"
          @click="run"
          >{{ pending ? "试跑中…" : "模拟试跑" }}</BaseButton
        >
        <span v-if="trial" role="status"
          >{{
            trial.status === "completed"
              ? "断言通过"
              : statusLabel(trial.status)
          }}
          {{ trial.assertions?.message }}</span
        >
        <BaseButton
          v-if="
            trial && !pending && ['running', 'queued'].includes(trial.status)
          "
          class="small"
          @click="follow(trial)"
          >刷新进度</BaseButton
        >
      </div>
      <div
        v-for="(turn, index) in trial?.assertions?.evidence_refs"
        :key="turn.run_id"
        class="turn"
      >
        <span
          >第 {{ Number(index) + 1 }} 轮 ·
          {{ !turn.tested ? "未设断言" : turn.passed ? "通过" : "未通过" }} ·
          加载 {{ turn.skill_reads?.length || 0 }} 次 · 动作
          {{ turn.actions.length }} 次</span
        >
        <RouterLink :to="{ path: '/runs', query: { id: turn.run_id } }"
          >查看执行过程 →</RouterLink
        >
      </div>
      <div
        v-for="(check, i) in trial?.assertions?.assertions?.filter(
          (c: any) => !c.passed,
        )"
        :key="i"
        class="error"
      >
        第 {{ check.turn }} 轮 {{ check.check }} 未通过，预期
        {{ check.expected }}，实际 {{ check.actual }}
      </div>
    </template>
  </section>
</template>
<style scoped>
.skill-trials {
  padding: 18px;
  margin: 16px 0;
  overflow-wrap: anywhere;
}
.turn {
  display: flex;
  justify-content: space-between;
  gap: 8px;
  flex-wrap: wrap;
  border-top: 1px solid var(--line);
  padding-top: 10px;
  font-size: 13px;
}
.turn a {
  color: var(--brand);
}
</style>
