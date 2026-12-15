<script setup lang="ts">
import { computed } from "vue";
import { pretty } from "../api";
const props = defineProps<{ report: any }>();
const groups = computed(() =>
  props.report.baseline
    ? [props.report.baseline, props.report.candidate]
    : [props.report],
);
function problems(group: any, index: number) {
  return (
    group.assertions?.filter((a: any) => a.turn === index && !a.passed) || []
  );
}
</script>
<template>
  <div
    class="form-stack"
    v-if="report.baseline || report.evidence_refs?.[0]?.run_id"
  >
    <p v-if="report.baseline">
      对比字段 {{ report.factor }} · 通过 {{ report.passed_groups }} / 2 组 ·
      {{
        report.differences.length
          ? "首处差异在第 " + report.differences[0].turn + " 轮"
          : "两版未发现差异"
      }}
    </p>
    <div class="form-grid">
      <article class="action-card" v-for="(g, n) in groups" :key="n">
        <strong
          >{{ n ? "对比版" : "基准版" }} ·
          {{
            g.passed ? "已测项通过" : "首次失败在第 " + g.first_failure + " 轮"
          }}</strong
        >
        <p>{{ g.elapsed_ms }} ms · {{ g.tokens ?? "未知" }} tokens</p>
        <p v-if="g.untested_turns?.length">
          未设断言的轮次 {{ g.untested_turns.join("、") }}
        </p>
      </article>
    </div>
    <section
      v-for="(turn, i) in groups[0].evidence_refs"
      :key="turn.run_id"
      class="test-step"
    >
      <strong
        >第 {{ Number(i) + 1 }} 轮 · {{ turn.sender_id }}
        {{ turn.goal }}</strong
      >
      <p
        v-for="diff in report.differences?.filter(
          (d: any) => d.turn === Number(i) + 1,
        )"
        :key="diff.turn"
      >
        差异项 {{ diff.fields.join("、") }}
      </p>
      <div class="form-grid">
        <article v-for="(g, n) in groups" :key="n" class="turn">
          <p>
            {{ n ? "对比版" : "基准版" }} · {{ g.evidence_refs[i].status }} ·
            {{
              !g.evidence_refs[i].tested
                ? "未测"
                : g.evidence_refs[i].passed
                  ? "通过"
                  : "失败"
            }}
          </p>
          <p>
            {{
              g.evidence_refs[i].reply ||
              g.evidence_refs[i].reason ||
              "无文本回复"
            }}
          </p>
          <p class="hint">
            {{ g.evidence_refs[i].actions.length }} 次动作 · 生效
            {{ g.evidence_refs[i].applied ?? "未测" }} ·
            {{ g.evidence_refs[i].elapsed_ms }} ms
          </p>
          <pre v-for="fail in problems(g, Number(i) + 1)" class="detail-pre">{{
            pretty(fail)
          }}</pre>
          <details>
            <summary>动作、任务与证据</summary>
            <pre class="detail-pre">{{ pretty(g.evidence_refs[i]) }}</pre>
          </details>
        </article>
      </div>
    </section>
  </div>
</template>
<style scoped>
.turn {
  min-width: 0;
  overflow-wrap: anywhere;
}
.turn p {
  white-space: pre-wrap;
}
</style>
