<script setup lang="ts">
import { ref, watch } from "vue";
import { dialog } from "../dialogs";
const value = ref("");
watch(dialog, () => {
  value.value = "";
});
function answer(result: string | null) {
  dialog.value?.resolve(result);
  dialog.value = null;
}
</script>
<template>
  <BaseModal
    :model-value="!!dialog"
    :title="dialog?.title || ''"
    @update:model-value="answer(null)"
  >
    <form
      v-if="dialog"
      class="form-stack"
      @submit.prevent="answer(value.trim())"
    >
      <p>{{ dialog.message }}</p>
      <label v-if="dialog.input"
        >{{ dialog.input
        }}<input v-model="value" required autofocus autocomplete="off"
      /></label>
      <div class="toolbar" style="justify-content: flex-end">
        <BaseButton
          type="button"
          :autofocus="!dialog.input"
          @click="answer(null)"
          >取消</BaseButton
        >
        <BaseButton
          :variant="dialog.danger ? 'danger' : 'primary'"
          type="submit"
          :disabled="!!dialog.input && !value.trim()"
          >{{ dialog.confirm }}</BaseButton
        >
      </div>
    </form>
  </BaseModal>
</template>
