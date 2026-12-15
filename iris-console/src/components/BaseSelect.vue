<script setup lang="ts">
import { computed } from "vue";
defineOptions({ inheritAttrs: false });
type Selection = string | string[];
const props = defineProps<{
  modelValue?: Selection;
  value?: Selection;
  multiple?: boolean;
}>();
const emit = defineEmits<{
  "update:modelValue": [value: Selection];
  change: [event: Event];
}>();
const selection = computed({
  get: () => props.modelValue ?? props.value ?? (props.multiple ? [] : ""),
  set: (value: Selection) => emit("update:modelValue", value),
});
</script>
<template>
  <span class="base-select">
    <select
      v-model="selection"
      v-bind="$attrs"
      :multiple="multiple"
      @change="emit('change', $event)"
    >
      <slot />
    </select>
    <AppIcon v-if="!multiple" name="down" :size="16" />
  </span>
</template>
<style scoped>
.base-select {
  position: relative;
  display: inline-flex;
  min-width: 0;
  max-width: 100%;
  align-items: center;
}
select:not([multiple]) {
  appearance: none;
  padding-right: 34px;
  text-overflow: ellipsis;
  cursor: pointer;
}
select[multiple] {
  min-height: 108px;
}
select:disabled {
  cursor: default;
  background-color: #f8fafc;
  color: var(--muted);
}
.app-icon {
  position: absolute;
  right: 11px;
  pointer-events: none;
  color: var(--muted);
}
@media (forced-colors: active) {
  select:not([multiple]) {
    appearance: auto;
  }
  .app-icon {
    display: none;
  }
}
</style>
