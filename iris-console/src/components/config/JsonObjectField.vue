<script setup lang="ts">
import { ref } from "vue";
const props = defineProps<{
  label: string;
  value?: Record<string, unknown>;
  rows: number;
}>();
const emit = defineEmits<{
  change: [value: Record<string, unknown> | undefined];
}>();
const invalid = defineModel<boolean>("invalid", { required: true });
// 切换版本时编辑器整体重建。本地保留未写完的 JSON，避免更新其他设置时丢失输入。
const text = ref(JSON.stringify(props.value ?? {}, null, 2));
function input(event: Event) {
  text.value = (event.target as HTMLTextAreaElement).value;
  try {
    const value = JSON.parse(text.value.trim() || "{}");
    if (value === null || typeof value !== "object" || Array.isArray(value)) {
      invalid.value = true;
      return;
    }
    invalid.value = false;
    emit("change", Object.keys(value).length ? value : undefined);
  } catch {
    invalid.value = true;
  }
}
</script>
<template>
  <label
    >{{ label }}
    <textarea
      :aria-label="label"
      :aria-invalid="invalid"
      :rows="rows"
      :value="text"
      spellcheck="false"
      @input="input"
    />
    <span v-if="invalid" class="error" role="alert"
      >请填写有效的 JSON 对象，或清空此项。</span
    >
  </label>
</template>
