<script setup lang="ts">
import { ref } from "vue";
import { api, pretty } from "../../api";
import { useSubmission } from "../../submission";
import { checks } from "./model-checks";
const props = defineProps<{
  kind: string;
  version: any;
  dirty: boolean;
  id: string;
}>();
const { busy, submit } = useSubmission();
const report = ref(props.version.capability_report || {}),
  size = ref(8192),
  active = ref("");
const base = "/configs/" + props.id + "/versions/" + props.version.id;
const fixture = ref(
  pretty({
    arguments: {},
    rules: [{ when: {}, kind: "success", applied: false, output: {} }],
  }),
);
const result = ref<any>(null);
async function probe(names: string[]) {
  await submit(async () => {
    try {
      for (const name of names) {
        active.value = name;
        report.value = await api(base + "/capabilities", "POST", {
          check: name,
          length: size.value,
        });
        props.version.capability_report = report.value;
      }
    } finally {
      active.value = "";
    }
  });
}
async function simulate() {
  await submit(async () => {
    result.value = null;
    result.value = await api(
      base + "/simulate",
      "POST",
      JSON.parse(fixture.value),
    );
  });
}
</script>
<template>
  <details class="version-details">
    <summary>
      {{ kind === "tool" ? "独立调试 · 模拟工具" : "模型能力检测" }}
    </summary>
    <p v-if="dirty" class="hint">请先保存当前配置，检测使用已保存的版本。</p>
    <div v-if="kind === 'tool'" class="form-stack">
      <p class="hint">
        仅校验参数、模拟返回和业务判定，不会连接业务系统。按顺序匹配第一条
        when。kind 支持 success、empty、multiple、rejected、timeout、unknown。
      </p>
      <label>参数与模拟规则<JsonEditor v-model="fixture" :rows="12" /></label>
      <p class="hint">
        验证执行前审批请用 API 调试或在体验台勾选「模拟业务工具」。将 rules
        数组复制到测试用例 simulation 对应的工具名下即可复用。
      </p>
      <BaseButton type="button" :disabled="busy || dirty" @click="simulate"
        >运行模拟</BaseButton
      >
      <pre class="detail-pre" v-if="result">{{ pretty(result) }}</pre>
    </div>
    <div v-else class="form-stack">
      <p class="hint">
        合成输入会发往此版本的模型端点并计入用量。全项最多 10
        次请求，包含两次色块图测试。工具仅检查模型输出。
      </p>
      <div class="toolbar">
        <label
          >长输入字符数<input
            type="number"
            min="1024"
            max="128000"
            v-model.number="size" /></label
        ><BaseButton
          type="button"
          :disabled="busy || dirty"
          @click="probe(Object.keys(checks))"
          >检测全部能力</BaseButton
        >
      </div>
      <div v-for="(label, name) in checks" :key="name" class="check-row">
        <div>
          <strong>{{ label }}</strong>
          <span :class="{ failed: report[name]?.status === 'failed' }">{{
            active === name
              ? "检测中…"
              : report[name]?.status === "passed"
                ? "通过"
                : report[name]?.status === "failed"
                  ? "失败"
                  : "未测"
          }}</span>
          <small v-if="report[name]?.reason">{{ report[name].reason }}</small>
          <details v-if="report[name]?.requests">
            <summary>条件与用量 · {{ report[name].elapsed_ms }} ms</summary>
            <pre class="detail-pre">{{ pretty(report[name]) }}</pre>
          </details>
        </div>
        <BaseButton
          class="small"
          type="button"
          :disabled="busy || dirty"
          @click="probe([String(name)])"
          >检测</BaseButton
        >
      </div>
    </div>
  </details>
</template>
<style scoped>
.check-row {
  display: flex;
  align-items: start;
  justify-content: space-between;
  gap: 12px;
  padding: 8px 0;
  border-bottom: 1px solid var(--border);
}
.check-row > div {
  min-width: 0;
}
.check-row small {
  display: block;
  margin: 5px 0;
}
.check-row span {
  margin-left: 10px;
}
.failed {
  color: #b43c22;
}
</style>
