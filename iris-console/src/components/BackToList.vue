<script setup lang="ts">
defineProps<{ label: string }>();
</script>
<template>
  <BaseButton type="button" class="back-to-list" variant="ghost"
    ><AppIcon name="back" :size="16" />返回 {{ label }} 列表</BaseButton
  >
</template>
