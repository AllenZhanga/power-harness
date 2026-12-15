<script setup lang="ts">
import { ref, onMounted } from "vue";
import { api } from "../../api";
import { useDocument } from "./useDocument";
const props = defineProps<{
    modelValue: string;
    readonly: boolean;
    references: any[];
  }>(),
  emit = defineEmits<{ (e: "update:modelValue", v: string): void }>();
const { doc, update } = useDocument(props, emit);
const defaults = ref<any>({});
onMounted(async () => {
  defaults.value = await api("/config-templates/workspace");
});
const runtimeLabels: Record<string, string> = {
  respond: "明确结束状态 · 仅作为 respond 工具说明",
  correction: "输出协议出错或护栏允许纠正时 · 纠正反馈",
  prefetch: "知识库预检索 · 有候选原文进入请求时",
};
const budgets = [
  ["max_model_calls", "模型调用次数"],
  ["max_tool_calls", "工具调用次数"],
  ["max_same_action_retries", "相同参数重试次数"],
  ["max_active_duration_ms", "活动时间（毫秒）"],
  ["max_input_chars", "输入字符数"],
  ["max_output_tokens_per_call", "每轮输出 Token"],
];
</script>
<template>
  <fieldset :disabled="readonly" class="config-form form-stack">
    <p class="hint">
      默认设置供没有指定模型和预算的 Agent 使用，发布后对新会话生效。Agent
      可在允许上限内覆盖预算。
    </p>
    <label
      >默认对话模型<BaseSelect
        aria-label="默认对话模型"
        :value="doc.default_model"
        @change="
          update('default_model', ($event.target as HTMLSelectElement).value)
        "
      >
        <option disabled value="">未指定，需在 Agent 中选择模型</option>
        <option
          v-if="doc.default_model?.includes('@')"
          :value="doc.default_model"
        >
          {{ doc.default_model }} · 固定版本
        </option>
        <option
          v-for="m in references.filter(
            (r) =>
              r.kind === 'model' &&
              r.model_type === 'chat' &&
              r.status === 'active' &&
              r.published_version_id,
          )"
          :key="m.id"
          :value="m.config_key"
        >
          {{ m.name }}
        </option>
      </BaseSelect></label
    >
    <label
      >模型连接探测文本<textarea
        aria-label="模型连接探测文本"
        :value="doc.probe_prompt || ''"
        rows="3"
        @input="
          update('probe_prompt', ($event.target as HTMLTextAreaElement).value)
        "
      />
    </label>
    <section>
      <h3>资源预算</h3>
      <p class="hint">限制运行消耗，处理顺序仍由模型决定。</p>
      <div class="budget-table">
        <div class="budget-row budget-head">
          <span>项目</span><span>默认值</span><span>允许上限</span>
        </div>
        <div v-for="[key, title] in budgets" :key="key" class="budget-row">
          <span>{{ title }}</span><input
            :aria-label="title + '默认值'"
            type="number"
            min="0"
            :value="doc.budget_defaults?.[key]"
            @input="
              update(
                'budget_defaults.' + key,
                Number(($event.target as HTMLInputElement).value),
              )
            "
          /><input
            :aria-label="title + '允许上限'"
            type="number"
            min="0"
            :value="doc.budget_limits?.[key]"
            @input="
              update(
                'budget_limits.' + key,
                Number(($event.target as HTMLInputElement).value),
              )
            "
          />
        </div>
      </div>
    </section>
    <h3>通用提示词</h3>
    <label
      >JSON 返回格式说明<textarea
        aria-label="JSON 返回格式说明"
        :value="doc.json_output_instructions || ''"
        rows="4"
        @input="
          update(
            'json_output_instructions',
            ($event.target as HTMLTextAreaElement).value,
          )
        "
      />
    </label>
    <label
      >默认护栏审查提示词<textarea
        aria-label="默认护栏审查提示词"
        :value="doc.guardrail_instructions || ''"
        rows="4"
        @input="
          update(
            'guardrail_instructions',
            ($event.target as HTMLTextAreaElement).value,
          )
        "
      />
    </label>
    <details>
      <summary>运行提示词</summary>
      <p class="hint">
        仅在对应能力启用或事件发生时发送。未设置时显示平台模板，清空并发布可关闭该段提示。权限、预算与回执校验始终按配置执行。
      </p>
      <label v-for="(label, key) in runtimeLabels" :key="key">
        {{ label }}
        <textarea
          :aria-label="label + '提示词'"
          :value="
            doc.runtime_instructions?.[key] ??
            defaults.runtime_instructions?.[key] ??
            ''
          "
          rows="4"
          @input="
            update(
              'runtime_instructions.' + key,
              ($event.target as HTMLTextAreaElement).value,
            )
          "
        />
      </label>
    </details>
    <details>
      <summary>平台工具说明</summary>
      <p class="hint">
        仅选择相应工具时提供给模型，可在实际请求中核对。不再额外选择环境提示模板。
      </p>
      <label
        v-for="name in [
          'respond',
          'update_task',
          'write_memory',
          'write_memory_advanced',
          'read_memory',
          'read_session_history',
          'read_run_result',
          'read_tool_result',
          'search_knowledge',
          'read_knowledge',
          'activate_skill',
          'read_skill_resource',
        ]"
        :key="name"
        >{{
          name === "write_memory_advanced"
            ? "高级记忆补充说明（仅开启高级参数时追加）"
            : name + " 工具说明"
        }}<textarea
          :aria-label="name + ' 工具说明'"
          :value="
            doc.tool_descriptions?.[name] ??
            (['update_task', 'read_memory', 'write_memory_advanced'].includes(
              name,
            )
              ? defaults.tool_descriptions?.[name]
              : '')
          "
          rows="3"
          @input="
            update(
              'tool_descriptions.' + name,
              ($event.target as HTMLTextAreaElement).value,
            )
          "
        />
      </label>
    </details>
  </fieldset>
</template>
