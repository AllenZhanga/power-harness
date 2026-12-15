<script setup lang="ts">
import { statusLabel } from "../api";
defineProps<{ status: string }>();
</script>
<template>
  <span class="badge" :class="status"
    ><slot>{{ statusLabel(status) }}</slot></span
  >
</template>
