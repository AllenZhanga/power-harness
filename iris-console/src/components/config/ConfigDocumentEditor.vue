<script setup lang="ts">
import { ref, computed, watch } from "vue";
import ModelConfigForm from "./ModelConfigForm.vue";
import AgentConfigForm from "./AgentConfigForm.vue";
import ToolConfigForm from "./ToolConfigForm.vue";
import SkillConfigForm from "./SkillConfigForm.vue";
import WorkspaceConfigForm from "./WorkspaceConfigForm.vue";
import AgentApiContract from "./AgentApiContract.vue";
import PromptChainInspector from "./PromptChainInspector.vue";
const props = defineProps<{
    kind: string;
    agentKey?: string;
    modelValue: string;
    readonly: boolean;
    references: any[];
    executors?: string[];
  }>(),
  emit = defineEmits<{ (e: "update:modelValue", v: string): void }>();
const problem = defineModel<string>("problem", { default: "" });
const apiKey = defineModel<string>("apiKey", { default: "" });
const forms: Record<string, any> = {
  model: ModelConfigForm,
  agent: AgentConfigForm,
  tool: ToolConfigForm,
  skill: SkillConfigForm,
  workspace: WorkspaceConfigForm,
};
const mode = ref("form"),
  form = computed(() => forms[props.kind]);
watch(
  () => props.readonly,
  (readonly) => {
    if (!readonly) mode.value = "form";
  },
);
watch(
  () => props.kind,
  () => (mode.value = "form"),
);
</script>
<template>
  <div class="document-editor">
    <div class="editor-mode">
      <span>{{ readonly ? "当前查看内容" : "编辑后保存并发布" }}</span>
      <div>
        <BaseButton
          v-if="form"
          class="small"
          :class="{ active: mode === 'form' }"
          @click="mode = 'form'"
          >{{ kind === "agent" ? "设置" : "表单" }}</BaseButton><BaseButton
          v-if="kind === 'agent'"
          class="small"
          :class="{ active: mode === 'chain' }"
          :disabled="!!problem"
          @click="mode = 'chain'"
          >实际生效内容</BaseButton
        >
        <BaseButton
          v-if="kind === 'agent'"
          class="small"
          :class="{ active: mode === 'api' }"
          :disabled="!!problem"
          @click="mode = 'api'"
          >对接接口</BaseButton
        >
        <details v-if="kind === 'agent'" class="developer-view">
          <summary>开发者</summary>
          <BaseButton
            class="small"
            :class="{ active: mode === 'json' }"
            :disabled="!!problem"
            @click="mode = 'json'"
            >JSON</BaseButton
          >
        </details>
        <BaseButton
          v-else
          class="small"
          :class="{ active: mode === 'json' || !form }"
          :disabled="!!problem || !!apiKey"
          :title="apiKey ? '请先保存或清空 API Key' : undefined"
          @click="mode = 'json'"
          >JSON</BaseButton
        >
      </div>
    </div>
    <component
      v-if="form && mode === 'form'"
      :is="form"
      :model-value="modelValue"
      :readonly="readonly"
      v-bind="
        kind === 'tool' || kind === 'skill'
          ? {
              ...(kind === 'tool' ? { executors } : {}),
              problem,
              'onUpdate:problem': (v: string) => (problem = v),
            }
          : kind === 'agent'
            ? {
                references,
                problem,
                'onUpdate:problem': (value: string) => (problem = value),
              }
            : kind === 'workspace'
              ? { references }
              : kind === 'model'
                ? {
                    apiKey,
                    'onUpdate:apiKey': (value: string) => (apiKey = value),
                  }
                : {}
      "
      @update:model-value="(v: string) => emit('update:modelValue', v)"
    /><PromptChainInspector
      v-else-if="kind === 'agent' && mode === 'chain'"
      :document="modelValue"
    /><AgentApiContract
      v-else-if="kind === 'agent' && mode === 'api'"
      :document="modelValue"
      :agent-key="agentKey"
    /><label v-else
      >配置内容 JSON<JsonEditor
        :model-value="modelValue"
        :readonly="readonly"
        :rows="22"
        @update:model-value="(v: string) => emit('update:modelValue', v)"
    /></label>
  </div>
</template>
