<script setup lang="ts">
defineProps<{
  title: string;
  modelValue: string[];
  options: any[];
  readonly: boolean;
}>();
const emit = defineEmits<{ (e: "update:modelValue", value: string[]): void }>();
function toggle(current: string[], key: string, checked: boolean) {
  const values = new Set(current);
  checked ? values.add(key) : values.delete(key);
  emit("update:modelValue", [...values]);
}
</script>
<template>
  <div class="capability-picker">
    <h3>{{ title }} <small>已发布配置</small></h3>
    <div class="checkbox-grid">
      <label v-for="item in options" :key="item.id" class="check-label"
        ><input
          type="checkbox"
          :disabled="readonly"
          :checked="modelValue.includes(item.config_key)"
          @change="
            toggle(
              modelValue,
              item.config_key,
              ($event.target as HTMLInputElement).checked,
            )
          "
        />{{ item.name }}</label
      ><span v-if="!options.length" class="hint">暂无可用配置</span>
    </div>
  </div>
</template>
