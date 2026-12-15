<script setup lang="ts">
import { ref, watch } from "vue";
import JsonObjectField from "./JsonObjectField.vue";
const problem = defineModel<string>("problem", { default: "" });
const invalid = ref(false);
watch(invalid, (v) => (problem.value = v ? "业务契约" : ""));

import SchemaFields from "./SchemaFields.vue";
import { useDocument } from "./useDocument";
const props = defineProps<{
    modelValue: string;
    readonly: boolean;
    executors?: string[];
  }>(),
  emit = defineEmits<{ (e: "update:modelValue", v: string): void }>();
const { doc, update } = useDocument(props, emit);
function setEffect(effect: string) {
  const next: Record<string, any> = { ...doc.value, effect };
  if (effect === "read") delete next.approval;
  emit("update:modelValue", JSON.stringify(next, null, 2));
}
</script>
<template>
  <fieldset :disabled="readonly" class="config-form form-stack">
    <p class="hint">
      工具执行上下文由平台在每次调用时提供，PowerHarness
      补充可信的应用、会话和动作标识。它与模型生成的参数分开；HTTP 使用
      X-Iris-Execution-Context，Java 和 caller 接收同一份记录。
    </p>
    <div class="form-grid">
      <label
        >模型可见工具名<input
          :value="doc.name || ''"
          placeholder="create_ticket"
          @input="
            update('name', ($event.target as HTMLInputElement).value)
          " /></label
      ><label
        >操作类型<BaseSelect
          aria-label="操作类型"
          :value="doc.effect || 'read'"
          @change="setEffect(($event.target as HTMLSelectElement).value)"
        >
          <option value="read">只读查询</option>
          <option value="write">业务写操作</option>
        </BaseSelect></label
      >
    </div>
    <label
      >工具用途<textarea
        :value="doc.description || ''"
        rows="2"
        @input="
          update('description', ($event.target as HTMLTextAreaElement).value)
        "
      ></textarea>
    </label>
    <div class="form-grid">
      <label
        >执行方式<BaseSelect
          aria-label="执行方式"
          :value="doc.execution_mode || 'caller'"
          @change="
            update('execution_mode', ($event.target as HTMLSelectElement).value)
          "
        >
          <option value="caller">调用方执行</option>
          <option value="java">Java 执行器</option>
          <option value="http">服务端 HTTP</option>
        </BaseSelect></label
      ><label v-if="doc.execution_mode === 'java'"
        >Java 执行器<BaseSelect
          aria-label="Java 执行器"
          :value="doc.handler || ''"
          @change="
            update('handler', ($event.target as HTMLSelectElement).value)
          "
        >
          <option disabled value="">请选择 Java 执行器</option>
          <option v-for="name in executors" :key="name" :value="name">
            {{ name }}
          </option>
        </BaseSelect></label
      ><label v-if="doc.execution_mode === 'http'"
        >HTTPS 地址<input
          :value="doc.url || ''"
          placeholder="https://api.example.com/tool"
          @input="update('url', ($event.target as HTMLInputElement).value)"
      /></label>
    </div>
    <div v-if="doc.execution_mode === 'http'" class="form-grid">
      <label
        >HTTP 方法<BaseSelect
          aria-label="HTTP 方法"
          :value="doc.method || 'POST'"
          @change="update('method', ($event.target as HTMLSelectElement).value)"
        >
          <option value="POST">POST · 参数为 JSON 请求体</option>
          <option value="GET">GET · 参数为查询字符串</option>
        </BaseSelect></label
      >
      <label
        >超时（毫秒）<input
          type="number"
          min="1"
          max="30000"
          :value="doc.timeout_ms || 10000"
          @input="
            update(
              'timeout_ms',
              Number(($event.target as HTMLInputElement).value),
            )
          "
      /></label>
      <label
        >鉴权 Secret 引用（可选）<input
          :value="doc.secret_ref || ''"
          placeholder="business-api-key"
          @input="
            update(
              'secret_ref',
              ($event.target as HTMLInputElement).value || undefined,
            )
          "
      /></label>
    </div>
    <SchemaFields
      title="输入字段"
      :model-value="doc.input_schema || {}"
      :readonly="readonly"
      @update:model-value="(v) => update('input_schema', v)"
    />
    <SchemaFields
      title="输出字段（可选）"
      :model-value="doc.output_schema || {}"
      :readonly="readonly"
      @update:model-value="(v) => update('output_schema', v)"
    />
    <label v-if="doc.execution_mode === 'java'"
      >执行器扩展参数 JSON<JsonEditor
        :model-value="JSON.stringify(doc.parameters || {}, null, 2)"
        :readonly="readonly"
        :rows="10"
        @update:model-value="
          (v: string) => {
            try {
              update('parameters', JSON.parse(v));
            } catch {}
          }
        "
    /></label>
    <label
      >适用与禁用条件、调用示例、字段含义和异常处理<textarea
        rows="4"
        :value="doc.guidance || ''"
        @input="
          update(
            'guidance',
            ($event.target as HTMLTextAreaElement).value || undefined,
          )
        "
      />
    </label>
    <template v-if="doc.effect === 'write'">
      <label class="inline-check">
        <input
          type="checkbox"
          :checked="doc.approval?.required === true"
          @change="
            update(
              'approval',
              ($event.target as HTMLInputElement).checked
                ? { required: true, timeout_seconds: 86400 }
                : undefined,
            )
          "
        />
        执行前由调用方审批
      </label>
      <template v-if="doc.approval?.required">
        <p class="hint">
          模型选好工具和参数后，PowerHarness
          暂停本次运行。接入平台决定由谁审批，再用具备 actions:approve 和
          runs:read 权限的密钥提交决定。其他人可以继续对话。
        </p>
        <label
          >审批有效期（秒）
          <input
            type="number"
            min="1"
            max="86400"
            step="1"
            required
            :value="doc.approval.timeout_seconds ?? 86400"
            @input="
              update(
                'approval.timeout_seconds',
                Number(($event.target as HTMLInputElement).value),
              )
            "
          />
        </label>
        <p class="hint">
          最长 24 小时。拒绝或超时均不执行。本次通过只对当前参数生效。{{
            doc.execution_mode === "caller"
              ? "通过后需另行认领并回传结果。"
              : "通过后由 PowerHarness 调用工具。"
          }}
        </p>
      </template>
      <p class="hint" v-else>
        按现有权限直接执行。需要后台审核的写操作可开启审批。
      </p>
    </template>
    <p class="hint" v-else>查询工具可用 matches 核对输入与返回的对象。</p>
    <p class="hint">可用 outcome 声明业务状态和回执路径。</p>
    <JsonObjectField
      v-model:invalid="invalid"
      label="业务契约 JSON"
      :rows="6"
      :value="doc.contract"
      @change="(v) => update('contract', v)"
    />
  </fieldset>
</template>
