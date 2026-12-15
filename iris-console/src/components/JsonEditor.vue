<script setup lang="ts">
import { computed } from "vue";
const model = defineModel<string>({ default: "{}" });
const props = withDefaults(
  defineProps<{ rows?: number | string; readonly?: boolean }>(),
  { rows: 8, readonly: false },
);
const visibleRows = computed(() =>
  Math.min(
    Number(props.rows),
    Math.max(
      6,
      model.value
        .split("\n")
        .reduce(
          (sum, line) => sum + Math.max(1, Math.ceil(line.length / 100)),
          0,
        ) + 1,
    ),
  ),
);
</script>
<template>
  <textarea
    v-model="model"
    class="code"
    :rows="visibleRows"
    :readonly="readonly"
    spellcheck="false"
    autocapitalize="off"
    autocomplete="off"
  ></textarea>
</template>
