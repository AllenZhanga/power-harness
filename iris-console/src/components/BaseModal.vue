<script setup lang="ts">
import BaseOverlay from "./BaseOverlay.vue";
defineProps<{
  title: string;
  busy?: boolean;
  wide?: boolean;
  compact?: boolean;
}>();
const open = defineModel<boolean>({ required: true });
</script>
<template>
  <BaseOverlay
    v-bind="$props"
    @update:model-value="open = $event"
    :drawer="false"
  >
    <slot />
    <template v-if="$slots.footer" #footer><slot name="footer" /></template>
  </BaseOverlay>
</template>
