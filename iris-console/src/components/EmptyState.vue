<script setup lang="ts">
withDefaults(
  defineProps<{ icon?: string; title: string; description?: string }>(),
  { icon: "empty" },
);
</script>
<template>
  <div class="empty">
    <div class="empty-icon"><AppIcon :name="icon" :size="26" /></div>
    <h3>{{ title }}</h3>
    <p v-if="description">{{ description }}</p>
    <slot />
  </div>
</template>
