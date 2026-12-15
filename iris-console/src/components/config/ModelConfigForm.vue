<script setup lang="ts">
import { computed, ref } from "vue";
import { useDocument } from "./useDocument";
const props = defineProps<{ modelValue: string; readonly: boolean }>(),
  emit = defineEmits<{ (e: "update:modelValue", v: string): void }>();
const { doc, update } = useDocument(props, emit);
const apiKey = defineModel<string>("apiKey", { default: "" });
const stored = computed(() =>
  String(doc.value.secret_ref).startsWith("model-key:"),
);
const optionError = ref("");
const compatible = () =>
  String(doc.value.provider).startsWith("openai-compatible");
function provider(value: string) {
  const next: Record<string, any> = { ...doc.value, provider: value };
  if (value !== doc.value.provider) {
    apiKey.value = "";
    for (const field of [
      "base_url",
      "secret_ref",
      "model_id",
      "dimensions",
      "query_prefix",
      "document_prefix",
      "batch_size",
      "rerank_path",
      "rerank_instructions",
      "request_options",
      "json_mode",
      "token_limit_field",
      "streaming",
      "vision",
    ])
      delete next[field];
  }
  if (value !== "deepseek") delete next.thinking;
  if (!value.startsWith("openai-compatible")) {
    for (const field of [
      "request_options",
      "json_mode",
      "token_limit_field",
      "streaming",
    ])
      delete next[field];
  }
  if (value.startsWith("mock")) {
    for (const field of ["base_url", "secret_ref", "vision", "timeout_seconds"])
      delete next[field];
  }
  emit("update:modelValue", JSON.stringify(next, null, 2));
}
function options(value: string) {
  try {
    const parsed = JSON.parse(value || "{}");
    if (!parsed || Array.isArray(parsed) || typeof parsed !== "object")
      throw Error("需要 JSON 对象");
    update("request_options", parsed);
    optionError.value = "";
  } catch (e: any) {
    optionError.value = e.message;
  }
}
</script>
<template>
  <fieldset :disabled="readonly" class="config-form form-stack">
    <div class="form-grid">
      <label
        >模型适配器<BaseSelect
          aria-label="模型适配器"
          :value="doc.provider || ''"
          @change="provider(($event.target as HTMLSelectElement).value)"
        >
          <option disabled value="">请选择模型适配器</option>
          <option value="deepseek">DeepSeek Chat / 视觉</option>
          <option value="openai-compatible">
            OpenAI 兼容 · 私有 Chat / 视觉
          </option>
          <option value="openai-compatible-asr">
            OpenAI 兼容 · 私有文件 ASR
          </option>
          <option value="openai-compatible-embedding">
            OpenAI 兼容 · Embedding
          </option>
          <option value="openai-compatible-rerank">兼容接口 · rerank</option>
          <option value="deepseek-asr">DeepSeek ASR</option>
          <option value="mock">Mock · 固定响应</option>
          <option value="mock-asr">Mock · 语音转写</option>
        </BaseSelect></label
      ><label v-if="!String(doc.provider).includes('asr') || compatible()"
        >模型 ID<input
          :value="doc.model_id || ''"
          placeholder="填写服务商提供的模型 ID"
          @input="
            update('model_id', ($event.target as HTMLInputElement).value)
          "
      /></label>
    </div>
    <template v-if="String(doc.provider).startsWith('deepseek') || compatible()"
      ><div class="form-grid">
        <label
          >API Key<input
            v-model.trim="apiKey"
            type="password"
            autocomplete="new-password"
            spellcheck="false"
            :placeholder="
              stored
                ? '已保存，留空沿用原密钥'
                : readonly
                  ? '新建版本后可填写'
                  : '粘贴模型服务商提供的 API Key'
            " /></label
        ><label v-if="doc.provider === 'deepseek' || compatible()"
          >连接超时（秒）<input
            type="number"
            min="5"
            max="90"
            :value="doc.timeout_seconds || 45"
            @input="
              update(
                'timeout_seconds',
                Number(($event.target as HTMLInputElement).value),
              )
            "
        /></label>
      </div>
      <p class="hint">
        <template v-if="apiKey"
          >保存后将使用新密钥。密钥加密存储，无法在控制台查看。</template
        >
        <template v-else-if="stored"
          >已加密保存 API Key。{{
            readonly ? "如需更换，请新建版本。" : "输入新密钥即可更换。"
          }}</template
        >
        <template v-else-if="doc.secret_ref"
          >当前使用部署端引用
          <code>{{ doc.secret_ref }}</code>，是否已配置需探测连接。{{
            readonly
              ? "新建版本后可直接填写 API Key。"
              : "填写 API Key 后将优先使用新密钥。"
          }}</template
        >
        <template v-else
          >密钥加密保存，保存后不再显示。{{
            compatible() ? "无需鉴权时可留空。" : ""
          }}</template
        >
      </p>
      <details v-if="!readonly && !apiKey">
        <summary>高级设置 · 使用部署端密钥引用</summary>
        <BaseButton
          v-if="stored"
          class="small"
          @click="update('secret_ref', undefined)"
          >移除此版本的 API Key</BaseButton
        >
        <label v-else
          >服务端密钥引用<input
            :value="doc.secret_ref || ''"
            placeholder="仅填写引用名，例如 deepseek-api-key"
            @input="
              update(
                'secret_ref',
                ($event.target as HTMLInputElement).value || undefined,
              )
            "
        /></label>
      </details>
      <label v-if="doc.provider === 'deepseek' || compatible()"
        >API 地址<input
          :value="
            doc.base_url || (compatible() ? '' : 'https://api.deepseek.com')
          "
          placeholder="https://inference.example/v1"
          @input="
            update('base_url', ($event.target as HTMLInputElement).value)
          " /></label
      ><label
        class="check-label"
        v-if="
          doc.provider === 'deepseek' || doc.provider === 'openai-compatible'
        "
        ><input
          type="checkbox"
          :checked="doc.vision"
          @change="
            update('vision', ($event.target as HTMLInputElement).checked)
          "
        />启用图片输入</label
      >
      <label v-if="doc.provider === 'deepseek'"
        >模型思考模式<BaseSelect
          aria-label="模型思考模式"
          :value="doc.thinking || 'disabled'"
          @change="
            update('thinking', ($event.target as HTMLSelectElement).value)
          "
        >
          <option value="enabled">开启</option>
          <option value="disabled">关闭</option>
        </BaseSelect></label
      >
      <p v-if="doc.provider === 'deepseek'" class="hint">
        思考内容仅用于模型工具往返，不作为回复或 SSE
        文字发送。调用仍受原预算限制。
      </p>
    </template>
    <template v-if="compatible()">
      <p class="hint">
        公网 HTTPS 地址可直接使用。请填到服务前缀（如
        /compatible-mode/v1），无需追加具体接口路径。 内网、HTTP
        或使用部署端密钥引用时，需由管理员授权该地址。
      </p>
      <template v-if="doc.provider === 'openai-compatible'">
        <label class="check-label"
          ><input
            type="checkbox"
            aria-label="模型支持流式"
            :checked="doc.streaming !== false"
            @change="
              update('streaming', ($event.target as HTMLInputElement).checked)
            "
          />模型支持流式响应</label
        >
        <details>
          <summary>供应商协议参数（高级）</summary>
          <div class="form-grid">
            <label
              >输出 Token 参数<BaseSelect
                aria-label="输出Token参数"
                :value="doc.token_limit_field || 'max_tokens'"
                @change="
                  update(
                    'token_limit_field',
                    ($event.target as HTMLSelectElement).value,
                  )
                "
              >
                <option value="max_tokens">max_tokens</option>
                <option value="max_completion_tokens">
                  max_completion_tokens
                </option>
              </BaseSelect></label
            >
            <label
              >JSON 约束方式<BaseSelect
                aria-label="JSON约束方式"
                :value="doc.json_mode || 'json_object'"
                @change="
                  update(
                    'json_mode',
                    ($event.target as HTMLSelectElement).value,
                  )
                "
              >
                <option value="json_object">response_format=json_object</option>
                <option value="prompt">格式提示与结果校验</option>
              </BaseSelect></label
            >
          </div>
          <p class="hint">
            按实际模型协议选择；格式提示方式不发送 response_format。Token
            上限始终使用运行预算。
          </p>
          <label
            >供应商扩展参数 JSON<JsonEditor
              :model-value="JSON.stringify(doc.request_options || {}, null, 2)"
              :readonly="readonly"
              label="供应商扩展参数 JSON"
              @update:model-value="options"
          /></label>
        </details>
      </template>
      <label v-else-if="String(doc.provider).includes('asr')"
        >ASR 扩展参数 JSON<JsonEditor
          :model-value="JSON.stringify(doc.request_options || {}, null, 2)"
          :readonly="readonly"
          label="ASR扩展参数 JSON"
          @update:model-value="options"
      /></label>
      <template v-if="doc.provider === 'openai-compatible-embedding'">
        <label
          >输出维度（可选）<input
            type="number"
            min="1"
            max="16000"
            :value="doc.dimensions || ''"
            @input="
              update(
                'dimensions',
                ($event.target as HTMLInputElement).value
                  ? Number(($event.target as HTMLInputElement).value)
                  : undefined,
              )
            "
        /></label>
        <label
          >单次向量化数量<input
            type="number"
            min="1"
            max="32"
            :value="doc.batch_size || 10"
            @input="
              update(
                'batch_size',
                Number(($event.target as HTMLInputElement).value),
              )
            "
        /></label>
        <details>
          <summary>模型要求的文本前缀（可选）</summary>
          <label
            >查询前缀<input
              :value="doc.query_prefix || ''"
              @input="
                update(
                  'query_prefix',
                  ($event.target as HTMLInputElement).value || undefined,
                )
              "
          /></label>
          <label
            >文档前缀<input
              :value="doc.document_prefix || ''"
              @input="
                update(
                  'document_prefix',
                  ($event.target as HTMLInputElement).value || undefined,
                )
              "
          /></label>
        </details>
        <p class="hint">
          调用基础地址下的
          /embeddings。维度留空使用模型默认值；知识库固定模型版本，切换后需要重新建立索引。
        </p>
      </template>
      <template v-if="doc.provider === 'openai-compatible-rerank'">
        <label
          >排序接口路径<BaseSelect
            :value="doc.rerank_path || '/reranks'"
            @change="
              update('rerank_path', ($event.target as HTMLSelectElement).value)
            "
          >
            <option value="/reranks">/reranks（百炼兼容接口）</option>
            <option value="/rerank">/rerank</option>
          </BaseSelect></label
        >
        <details>
          <summary>排序任务说明（可选）</summary>
          <textarea
            :value="doc.rerank_instructions || ''"
            @input="
              update(
                'rerank_instructions',
                ($event.target as HTMLTextAreaElement).value || undefined,
              )
            "
          />
        </details>
        <p class="hint">
          传入 model、query、documents、top_n；返回 results 中的 index 和
          relevance_score。百炼使用 qwen3-rerank，基础地址以 /compatible-api/v1
          结尾；Embedding 的基础地址可能不同，需分别配置。
        </p>
      </template>
      <p v-if="optionError" role="alert">{{ optionError }}</p>
    </template>
    <label v-if="doc.provider === 'mock-asr'"
      >模拟转写结果<textarea
        :value="doc.transcript || ''"
        rows="3"
        @input="
          update('transcript', ($event.target as HTMLTextAreaElement).value)
        "
      ></textarea>
    </label>
    <p v-if="doc.provider === 'mock'" class="hint">
      默认返回确定的回显。需要固定工具调用序列时，在 JSON 模式配置 script。
    </p>
  </fieldset>
</template>
