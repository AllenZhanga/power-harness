<script setup lang="ts">
import { mobile } from "../viewport";
const open = defineModel<boolean>({ required: true });
</script>

<template>
  <BaseDrawer v-if="mobile" v-model="open" title="更多操作">
    <div class="chat-options">
      <slot />
      <slot name="extra" />
    </div>
  </BaseDrawer>
  <slot v-else />
</template>

<style>
.chat-options {
  display: grid;
  gap: 12px;
  grid-template-columns: minmax(0, 1fr);
}
.chat-options > :is(button, a) {
  justify-content: flex-start;
  padding: 12px;
  font-size: 15px;
  overflow-wrap: anywhere;
  white-space: normal;
}
.chat-options > button.summary-strip {
  gap: 6px;
  font-size: 15px;
  flex-wrap: wrap;
  justify-content: space-between;
}
.chat-options > .summary-strip :is(.inspect, .metric) {
  display: none;
}
.chat-options .tool-mode {
  flex-direction: row;
  align-items: center;
  min-height: 44px;
  font-size: 15px;
}
</style>
