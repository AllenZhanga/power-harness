<script setup lang="ts">
import { computed } from "vue";
const props = defineProps<{ tenant: Record<string, any> }>();
const format = (n: number) =>
  n.toLocaleString("zh-CN", { maximumFractionDigits: 10 });
const yuan = (n: number) => "¥" + format(n);
function bytes(n: number) {
  const units = ["B", "KiB", "MiB", "GiB", "TiB", "PiB"];
  let unit = 0;
  while (n >= 1024 && unit < units.length - 1) {
    n /= 1024;
    unit++;
  }
  return format(Number(n.toFixed(3))) + " " + units[unit];
}
const meters = computed(() => {
  const t = props.tenant;
  return [
    {
      name: "Token",
      used: t.used_tokens,
      held: t.reserved_tokens,
      cap: t.monthly_token_limit,
      print: format,
    },
    {
      name: "费用预算",
      used: t.used_cost,
      held: t.reserved_cost,
      cap: t.monthly_cost_limit,
      print: yuan,
    },
    {
      name: "文件存储",
      used: t.storage_used_bytes,
      held: 0,
      cap: t.storage_limit_bytes,
      print: bytes,
    },
  ].map((m) => ({ ...m, ratio: m.cap ? (m.used + m.held) / m.cap : 0 }));
});
</script>
<template>
  <section class="quota" aria-label="配额使用情况">
    <div class="meters">
      <div
        v-for="m in meters"
        :key="m.name"
        :class="{ warning: m.ratio >= 0.8, full: m.ratio >= 1 }"
      >
        <div>{{ m.name }} <b v-if="m.ratio >= 1">已达上限</b></div>
        <strong>{{ m.print(m.used) }}</strong> /
        {{ m.cap ? m.print(m.cap) : "不限" }}
        <div class="track" v-if="m.cap">
          <i :style="{ width: Math.min(100, m.ratio * 100) + '%' }"></i>
        </div>
        <div v-if="m.held">另预留 {{ m.print(m.held) }}</div>
      </div>
    </div>
    <span
      >{{ tenant.period }} UTC ·
      {{
        tenant.price_per_million
          ? yuan(tenant.price_per_million) + " / 百万 Token"
          : "未设单价"
      }}<template v-if="tenant.estimated_tokens">
        · 含估算 {{ format(tenant.estimated_tokens) }} Token</template
      ><template v-if="tenant.unpriced_tokens">
        · 未计价 {{ format(tenant.unpriced_tokens) }} Token</template
      ></span
    >
  </section>
</template>
<style scoped>
.quota {
  margin-top: 8px;
  color: var(--muted);
  font-size: 12px;
  font-variant-numeric: tabular-nums;
}
.meters {
  display: grid;
  grid-template-columns: repeat(auto-fit, minmax(130px, 1fr));
  gap: 10px;
  margin-bottom: 8px;
}
strong {
  color: var(--ink);
  font-size: 14px;
}
.track {
  height: 5px;
  background: var(--line);
  border-radius: 5px;
  margin-top: 5px;
  overflow: hidden;
}
.track i {
  display: block;
  height: 100%;
  background: var(--brand);
}
.warning i {
  background: var(--color-warning);
}
.full i {
  background: var(--color-danger);
}
.full b {
  color: var(--color-danger);
  font-weight: 500;
}
</style>
