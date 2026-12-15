<script setup lang="ts">
import { onMounted, ref } from "vue";
const container = ref<HTMLDivElement>();
const selected = ref("public");
let render: ((url: string) => void) | undefined;
async function choose(kind: string) {
  selected.value = kind;
  render?.(kind === "public" ? "/openapi.json" : "/admin-openapi.json");
}
onMounted(async () => {
  const ui = await import("swagger-ui-dist/swagger-ui-bundle.js");
  await import("swagger-ui-dist/swagger-ui.css");
  render = (url: string) =>
    ui.default({
      url,
      domNode: container.value,
      deepLinking: true,
      persistAuthorization: false,
      supportedSubmitMethods: [],
      defaultModelsExpandDepth: -1,
    });
  render("/openapi.json");
});
</script>
<template>
  <PageHeader
    eyebrow="SIMPLE, STANDARD API"
    title="API 文档"
    description="通过 API Key 接入，首次自动创建会话。只传新消息与补充内容，PowerHarness 管理其余记忆。"
  >
    <template #actions
      ><RouterLink class="button primary" to="/api-debug"
        >模拟平台调用 →</RouterLink
      ><a
        class="button"
        :href="selected === 'public' ? '/openapi.json' : '/admin-openapi.json'"
        target="_blank"
        >下载 OpenAPI<AppIcon name="external" :size="15" /></a
    ></template>
  </PageHeader>
  <section v-if="selected === 'public'" class="panel api-quickstart">
    <div>
      <h2>三步接入对话</h2>
      <p class="hint">应用 Key 鉴权，参与者身份由接入平台核验。</p>
    </div>
    <ol>
      <li>
        <strong>发送消息</strong
        ><span>POST /api/v1/runs，传入 agent、messages 与可选 context。</span>
      </li>
      <li>
        <strong>选择等待方式</strong
        ><span>异步查询、阻塞等待或 SSE；阻塞超时后按 run_id 继续查询。</span>
      </li>
      <li>
        <strong>展示并续聊</strong
        ><span
          >reply 显示文字，result 处理业务 JSON。下一轮沿用
          session_id，只传新消息。</span
        >
      </li>
    </ol>
    <RouterLink to="/api-debug" class="text-link"
      >打开可编辑请求示例<AppIcon name="right" :size="15"
    /></RouterLink>
  </section>
  <div class="tabs">
    <BaseButton
      :class="{ active: selected === 'public' }"
      @click="choose('public')"
      >接入 API</BaseButton
    ><BaseButton
      :class="{ active: selected === 'admin' }"
      @click="choose('admin')"
      >管理 API</BaseButton
    >
  </div>
  <section class="panel table-scroll" aria-label="接口说明">
    <div ref="container"></div>
  </section>
</template>
