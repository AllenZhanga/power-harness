<script setup lang="ts">
import { ref, watch, useId, onBeforeUnmount } from "vue";
import { error, notice } from "../api";
const props = defineProps<{
  title: string;
  drawer?: boolean;
  busy?: boolean;
  wide?: boolean;
  compact?: boolean;
}>();
const open = defineModel<boolean>({ required: true });
const el = ref<HTMLDialogElement>();
const label = useId();
const feedback = ref("");
watch([error, notice], ([err, info]) => {
  if (open.value) feedback.value = err || info;
});
watch(
  open,
  (value) => {
    if (!value) el.value?.close();
    feedback.value = "";
  },
  { flush: "sync" },
);
watch(
  el,
  (dialog) => {
    if (dialog && open.value) dialog.showModal();
  },
  { flush: "post" },
);
onBeforeUnmount(() => el.value?.close());
function dismiss() {
  if (!props.busy) open.value = false;
}
const outside = ref(false);
</script>
<template>
  <Teleport to="body">
    <dialog
      v-if="open"
      ref="el"
      class="overlay"
      :class="{ drawer, wide, compact }"
      :aria-labelledby="label"
      @cancel.prevent="dismiss"
      @pointerdown="outside = $event.target === el"
      @click.self="outside && dismiss()"
    >
      <div class="overlay-frame">
        <div class="overlay-head">
          <h2 :id="label">{{ title }}</h2>
          <BaseButton
            type="button"
            class="icon-button"
            :disabled="busy"
            :aria-label="'关闭' + title"
            @click="dismiss"
            ><AppIcon name="close"
          /></BaseButton>
        </div>
        <div
          v-if="feedback && (error || notice)"
          :class="error ? 'error' : 'success'"
          :role="error ? 'alert' : 'status'"
        >
          {{ feedback }}
        </div>
        <div class="overlay-body"><slot /></div>
        <div v-if="$slots.footer" class="overlay-foot toolbar">
          <slot name="footer" />
        </div>
      </div>
    </dialog>
  </Teleport>
</template>
<style>
html:has(dialog.overlay[open]) {
  overflow: hidden;
}
.overlay {
  border: none;
  padding: 0;
  color: var(--ink);
  width: min(460px, calc(100vw - 32px));
  max-width: 100%;
  max-height: calc(100dvh - 32px);
  border-radius: 14px;
  box-shadow: 0 18px 64px #10182830;
}
.overlay::backdrop {
  background: rgba(16, 24, 40, 0.38);
}
.overlay.drawer {
  margin: 0 0 0 auto;
  width: min(560px, 100vw);
  height: 100dvh;
  max-height: 100dvh;
  border-radius: 0;
}
.overlay.drawer.wide {
  width: min(840px, 100vw);
}
.overlay.drawer.compact {
  width: min(340px, 100vw);
  margin: 0 auto 0 0;
}
.overlay-frame {
  display: flex;
  flex-direction: column;
  max-height: inherit;
  height: 100%;
  overflow-wrap: anywhere;
}
.overlay-head,
.overlay-foot {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 12px;
  padding: 14px 22px;
  flex: none;
}
.overlay-head {
  border-bottom: 1px solid var(--line);
}
.overlay-foot {
  border-top: 1px solid var(--line);
  justify-content: flex-end;
}
.overlay-body {
  padding: 22px;
  min-height: 0;
  overflow: auto;
  overscroll-behavior: contain;
  flex: 1;
}
.overlay-body > :first-child {
  margin-top: 0;
}
.overlay-body > :last-child {
  margin-bottom: 0;
}
.overlay-frame > [role] {
  padding: 12px 22px;
}
@media (max-width: 760px),
  (max-width: 1024px) and (max-height: 500px) and (pointer: coarse) {
  dialog.overlay {
    position: fixed;
    top: var(--visible-top, 0px);
    max-height: var(--visible-height, 100dvh);
    overflow: hidden;
    margin-block: 0;
  }
  dialog.overlay:not(.drawer) {
    width: 100%;
    margin-top: auto;
    bottom: calc(
      100dvh - var(--visible-height, 100dvh) - var(--visible-top, 0px)
    );
    border-radius: 18px 18px 0 0;
  }
  dialog.overlay.drawer {
    height: var(--visible-height, 100dvh);
  }
  .overlay-frame {
    padding: env(safe-area-inset-top) env(safe-area-inset-right)
      env(safe-area-inset-bottom) env(safe-area-inset-left);
  }
  .overlay.drawer:not(.compact) {
    width: 100vw;
  }
  .overlay-body {
    padding: 16px;
  }
  .overlay-head,
  .overlay-foot {
    padding: 8px 16px;
  }
  .overlay-foot {
    max-height: 35dvh;
    overflow: auto;
  }
}
</style>
