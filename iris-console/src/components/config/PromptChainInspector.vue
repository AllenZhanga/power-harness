<script setup lang="ts">
import { ref, watch, onMounted, onUnmounted } from "vue";
import { api, pretty } from "../../api";
import { executionDiagram, overviewDiagram } from "./execution-chain";
const props = defineProps<{ document: string }>();
const preview = ref<any>(null),
  loading = ref(false),
  error = ref(""),
  input = ref("你好"),
  context = ref("{}"),
  selected = ref("messages");
const fullDiagram = ref(false),
  svg = ref(""),
  overviewSvg = ref(""),
  svgUrl = ref("");
const budgetLabels: Record<string, string> = {
  max_model_calls: "模型调用次数",
  max_tool_calls: "工具调用次数",
  max_same_action_retries: "相同参数重试次数",
  max_active_duration_ms: "活动时间（毫秒）",
  max_input_chars: "输入字符数",
  max_output_tokens_per_call: "每轮输出 Token",
};
const parameterLabels: Record<string, string> = {
  model: "对话模型",
  max_tokens: "每轮输出 Token",
  thinking: "思考模式",
  timeout_seconds: "连接超时（秒）",
};
let sequence = 0,
  alive = true;
async function load() {
  const current = ++sequence;
  loading.value = true;
  error.value = "";
  preview.value = null;
  try {
    const result = await api("/config-previews/agent", "POST", {
      document: JSON.parse(props.document),
      input: input.value,
      context: JSON.parse(context.value),
    });
    if (alive && current === sequence) {
      preview.value = result.request_preview;
      preview.value.guardrail_preview = result.guardrail_preview;
    }
  } catch (e: any) {
    if (alive && current === sequence) error.value = e.message;
  } finally {
    if (alive && current === sequence) loading.value = false;
  }
}
watch(() => props.document, load, { immediate: true });
onMounted(async () => {
  try {
    const { default: mermaid } = await import("mermaid");
    mermaid.initialize({
      startOnLoad: false,
      securityLevel: "strict",
      theme: "neutral",
      flowchart: { htmlLabels: false, useMaxWidth: true },
    });
    const detail = await mermaid.render(
      "chain-" + crypto.randomUUID().slice(0, 8),
      executionDiagram,
    );
    if (alive) {
      svg.value = detail.svg;
      svgUrl.value = URL.createObjectURL(
        new Blob([detail.svg], { type: "image/svg+xml" }),
      );
    }
    const overview = await mermaid.render(
      "overview-" + crypto.randomUUID().slice(0, 8),
      overviewDiagram,
    );
    if (alive) overviewSvg.value = overview.svg;
  } catch {
    /* The textual request preview remains available. */
  }
});
onUnmounted(() => {
  alive = false;
  sequence++;
  if (svgUrl.value) URL.revokeObjectURL(svgUrl.value);
});
</script>
<template>
  <div class="chain-inspector">
    <div class="chain-intro">
      <div>
        <h3>实际发给模型的内容</h3>
        <p>
          空配置直接对话。按需加入目标、工具、技能与运行环境，由模型决定下一步。
        </p>
      </div>
    </div>
    <p class="chain-note">
      预览与运行共用请求组装器。这里使用示例消息，不调用 AI
      或执行工具；真实身份、记忆和工具返回内容请看运行记录的模型轮次。
    </p>
    <div class="toolbar">
      <BaseButton class="small" @click="fullDiagram = !fullDiagram">{{
        fullDiagram ? "返回主链路" : "查看完整分支图"
      }}</BaseButton><a
        v-if="svgUrl"
        class="button small"
        :href="svgUrl"
        download="iris-agent-execution.svg"
        >下载完整链路图（SVG）</a
      >
    </div>
    <div
      v-if="fullDiagram ? svg : overviewSvg"
      class="execution-diagram"
      :class="{ 'full-diagram': fullDiagram }"
      role="img"
      aria-label="Agent 完整执行链路图"
      v-html="fullDiagram ? svg : overviewSvg"
    ></div>
    <div class="form-grid">
      <label>示例消息<input aria-label="预览示例消息" v-model="input" /></label
      ><label
        >本轮补充 context JSON<textarea
          aria-label="预览补充内容"
          v-model="context"
          rows="3"
        />
      </label>
    </div>
    <BaseButton class="small" :disabled="loading" @click="load"
      >刷新当前配置</BaseButton
    >
    <p v-if="loading" role="status">正在组装实际请求…</p>
    <p v-if="error" role="alert" class="error inline">{{ error }}</p>
    <template v-if="preview">
      <p v-if="preview.sources?.prefetch_knowledge_bases?.length" class="hint">
        本轮会在首次模型请求前预检索
        {{
          preview.sources.prefetch_knowledge_bases.length
        }}
        个知识库。预览不查询资料，实际候选见运行记录。
      </p>
      <div class="chain-stage-tabs" role="group" aria-label="实际请求内容">
        <button
          v-for="[key, title] in [
            ['messages', '消息与提示词'],
            ['tools', '工具与 Skill'],
            ['parameters', '模型参数'],
            ['budget', '运行预算'],
            ['sources', '配置来源'],
          ]"
          :key="key"
          :aria-pressed="selected === key"
          :class="{ active: selected === key }"
          @click="selected = key"
        >
          {{ title }}
        </button>
      </div>
      <section v-if="preview.guardrail_preview" class="prompt-source-card">
        <h4>安全护栏的实际提示与请求</h4>
        <p class="hint">
          只在最终交付前执行；以下是配置预览，候选回复使用示例数据，运行轮次保存真实候选与判断。
        </p>
        <details>
          <summary>查看护栏提示、模型参数和 Schema</summary>
          <pre>{{ pretty(preview.guardrail_preview) }}</pre>
        </details>
      </section>
      <div v-if="selected === 'messages'" class="prompt-source-list">
        <article
          v-for="(message, index) in preview.messages"
          :key="index"
          class="prompt-source-card"
        >
          <h4>{{ Number(index) + 1 }} · {{ message.role }}</h4>
          <pre :data-testid="'effective-message-' + index">{{
            typeof message.content === "string"
              ? message.content
              : pretty(message.content)
          }}</pre>
        </article>
        <p
          v-if="!preview.messages.some((m: any) => m.role === 'system')"
          class="hint"
        >
          没有系统提示词；当前请求只包含用户消息及明确启用的环境数据。
        </p>
      </div>
      <div v-else-if="selected === 'tools'" class="prompt-source-list">
        <p v-if="!preview.tools.length" class="hint">未启用工具或 Skill。</p>
        <article
          v-for="tool in preview.tools"
          :key="tool.function.name"
          class="prompt-source-card"
        >
          <h4>{{ tool.function.name }}</h4>
          <p>{{ tool.function.description || "未配置额外说明" }}</p>
          <details>
            <summary>参数结构</summary>
            <pre>{{ pretty(tool.function.parameters) }}</pre>
          </details>
        </article>
      </div>
      <div v-else-if="selected === 'budget'" data-testid="effective-budget">
        <table>
          <thead>
            <tr>
              <th>参数</th>
              <th>生效值</th>
              <th>来自</th>
              <th>平台上限</th>
            </tr>
          </thead>
          <tbody>
            <tr v-for="(value, key) in preview.budget" :key="key">
              <td>{{ budgetLabels[String(key)] || key }}</td>
              <td>{{ value }}</td>
              <td>
                {{
                  String(preview.budget_sources[key]).startsWith("agent.")
                    ? "当前 Agent"
                    : "平台默认"
                }}
              </td>
              <td>{{ preview.budget_limits[key] }}</td>
            </tr>
          </tbody>
        </table>
        <details>
          <summary>查看参数标识与完整来源</summary>
          <pre class="detail-pre">{{
            pretty({
              values: preview.budget,
              sources: preview.budget_sources,
              limits: preview.budget_limits,
            })
          }}</pre>
        </details>
      </div>
      <div
        v-else-if="selected === 'parameters'"
        data-testid="effective-parameters"
      >
        <dl>
          <template v-for="(value, key) in preview.parameters" :key="key"
            ><dt>{{ parameterLabels[String(key)] || key }}</dt>
            <dd>{{ value }}</dd></template
          >
        </dl>
      </div>
      <pre v-else class="detail-pre" :data-testid="'effective-' + selected">{{
        pretty(preview[selected])
      }}</pre>
    </template>
  </div>
</template>
