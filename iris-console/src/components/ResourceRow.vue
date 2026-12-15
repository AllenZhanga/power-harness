<script setup lang="ts">
defineProps<{
  icon: string;
  title: string;
  subtitle?: string;
  summary?: string;
}>();
</script>
<template>
  <BaseButton type="button" class="resource-row">
    <span class="resource-icon"><AppIcon :name="icon" :size="20" /></span>
    <span class="resource-name"
      ><strong>{{ title }}</strong
      ><small v-if="subtitle" class="mono">{{ subtitle }}</small></span
    >
    <span class="resource-summary">{{ summary }}</span>
    <span class="resource-status" v-if="$slots.default"><slot /></span>
    <AppIcon name="next" :size="17" />
  </BaseButton>
</template>
