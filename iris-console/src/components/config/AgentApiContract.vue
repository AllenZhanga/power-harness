<script setup lang="ts">
import { computed } from "vue";
import { pretty } from "../../api";
const props = defineProps<{ document: string; agentKey?: string }>();
const doc = computed(() => {
  try {
    return JSON.parse(props.document);
  } catch {
    return {};
  }
});
const first = computed(() => ({
  agent: props.agentKey || "agent-key",
  messages: [
    {
      sender_id: "participant-id",
      client_message_id: "message-001",
      content: "你好，请介绍你的能力。",
    },
  ],
  context: { customer_id: "customer-001" },
  execution_context: {
    subject_id: "platform-user-001",
    scope_ref: "scope-001",
  },
}));
const next = {
  session_id: "sess_...",
  messages: [{ sender_id: "participant-id", content: "接着刚才的问题。" }],
};
const response = computed(() =>
  doc.value.output_format === "json"
    ? {
        session_id: "sess_...",
        run_id: "run_...",
        status: "completed",
        reply_id: "reply_...",
        reply: "已整理好结果。",
        result: { answer: "示例业务答案", items: [] },
      }
    : {
        session_id: "sess_...",
        run_id: "run_...",
        status: "completed",
        reply_id: "reply_...",
        reply: "你好，我们可以接着看。",
      },
);
const parameters = [
  [
    "execution_context",
    "可选 JSON 对象，最多2048字节",
    "平台提供的工具身份、范围和可选操作确认。仅本轮有效，不进入模型提示词，不能携带凭据",
  ],
  ["agent", "首轮按应用配置选填", "Agent 接入标识，后续传 session_id 时省略"],
  ["session_id", "续聊必填", "继续原会话；不用重传历史"],
  ["messages", "必填，1–20条", "只传新消息，每条包含 content"],
  [
    "messages[].sender_id",
    "多人场景必填",
    "稳定参与者身份，由接入方验证；不放模型配置",
  ],
  ["messages[].sender_name", "可选", "用于显示称呼"],
  [
    "messages[].client_message_id",
    "建议提供",
    "外部消息编号，用于重复消息识别",
  ],
  [
    "messages[].content",
    "必填",
    "文字字符串，或 text/image/audio/file 内容片段",
  ],
  [
    "context",
    "可选 JSON 对象",
    "补充业务信息；省略不清空历史，提示词引用 context 后进入模型请求",
  ],
];
</script>
<template>
  <div class="form-stack api-contract">
    <h3>调用参数与返回</h3>
    <p>
      Agent
      配置在管理页发布。外部接入只提交消息和身份，不传模型、提示词、工具、Skill、预算或护栏配置。
    </p>
    <p>
      <code>POST /api/v1/runs</code>，请求头：<code
        >Authorization: Bearer &lt;API Key&gt;</code
      >、<code>Content-Type: application/json</code>、<code
        >Idempotency-Key: &lt;本次请求唯一键&gt;</code
      >。重试同一请求复用同一个幂等键；可加
      <code>Prefer: wait=30</code>
      指定本次等待秒数（0–300），省略时默认等待60秒，可由部署端
      <code>IRIS_RUN_WAIT_SECONDS</code> 修改默认值。
      <code>Prefer: respond-async</code> 立即返回，并优先于 wait。
      等待到期返回202和原 run_id，后台继续执行；同键同请求体重试复用原 Run。
    </p>
    <div class="table-scroll">
      <table>
        <thead>
          <tr>
            <th>参数</th>
            <th>要求</th>
            <th>含义</th>
          </tr>
        </thead>
        <tbody>
          <tr v-for="[name, required, meaning] in parameters" :key="name">
            <td>
              <code>{{ name }}</code>
            </td>
            <td>{{ required }}</td>
            <td>{{ meaning }}</td>
          </tr>
        </tbody>
      </table>
    </div>
    <h4>首次调用</h4>
    <pre data-testid="api-first-request">{{ pretty(first) }}</pre>
    <h4>同一个会话继续，包括换人发言</h4>
    <pre>{{ pretty(next) }}</pre>
    <h4>当前 Agent 的完成返回示例</h4>
    <pre data-testid="api-completed-response">{{ pretty(response) }}</pre>
    <p>
      API 外层始终是 JSON。<code>reply</code> 是面向用户的文字或内容片段，<code
        >result</code
      >
      是业务 JSON 对象/数组。JSON 格式完成时必须有 result，也可附带
      reply；不会将业务 JSON 编码为 reply 字符串。
    </p>
    <div class="table-scroll">
      <table>
        <thead>
          <tr>
            <th>状态/字段</th>
            <th>含义与调用方处理</th>
          </tr>
        </thead>
        <tbody>
          <tr>
            <td>queued / running</td>
            <td>202：运行尚未结束，按 run_id 查询或订阅 SSE。</td>
          </tr>
          <tr>
            <td>completed / needs_input / handoff</td>
            <td>
              技术运行结束、需要补充或交接；按实际状态处理
              reply/result/handoff。
            </td>
          </tr>
          <tr>
            <td>needs_action + actions</td>
            <td>
              approval_required 等待平台审批，caller_execution_required
              等待认领和回填。Java/HTTP 由 PowerHarness 执行。
            </td>
          </tr>
          <tr>
            <td>failed / limit_reached / cancelled</td>
            <td>
              读取 error 与停止原因；护栏拦截为 failed +
              OUTPUT_BLOCKED，不交付原回复。
            </td>
          </tr>
          <tr>
            <td>reply_id</td>
            <td>生成回复的来源编号；实际展示或发送后提交交付回执。</td>
          </tr>
        </tbody>
      </table>
    </div>
    <h4>SSE</h4>
    <p>
      <code>GET /api/v1/runs/{run_id}/stream</code>。每个事件 data 都是
      JSON；<code>reply.delta</code> 的 delta 是文字，<code>reply.reset</code>
      清除上一轮草稿，最终事件用完整 reply/result 覆盖草稿。业务 JSON
      完整校验后一次交付。
    </p>
    <p v-if="doc.guardrail?.enabled" class="hint">
      本 Agent 开启了护栏：不发送未审文字增量。审查期间可收到
      guardrail.reviewing，通过后交付最终内容；拦截或审查失败不交付原文。这与关闭护栏时逐字实时显示的模式不同。
    </p>
    <p v-else class="hint">
      本 Agent 未开启护栏：文字在上游生成时通过 reply.delta 真流式传递。
    </p>
    <details>
      <summary>模型原始输出与 API 封装的区别</summary>
      <p>
        模型可以直接输出文字；要交付结构化数据时，可输出原生
        JSON（仅解析完整合法 JSON），也可调用 respond，参数包含
        reply/result。PowerHarness 校验后补上 session_id、run_id、reply_id
        和运行状态。业务工具的参数由模型提出，执行结果来自真实工具；最终 API
        信封不是模型自己编造的。
      </p>
    </details>
  </div>
</template>
