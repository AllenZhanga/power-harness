<script setup lang="ts">
withDefaults(
  defineProps<{
    variant?: "primary" | "secondary" | "danger" | "ghost";
    size?: "small" | "normal";
    busy?: boolean;
    type?: "button" | "submit" | "reset";
  }>(),
  { size: "normal", busy: false },
);
</script>
<template>
  <button
    :type="type"
    :class="[variant, size === 'small' ? 'small' : '']"
    :disabled="busy || undefined"
    :aria-busy="busy || undefined"
  >
    <slot />
  </button>
</template>
