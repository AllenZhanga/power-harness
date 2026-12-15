import { test, expect, APIRequestContext } from "@playwright/test";

const stamp = Date.now().toString(36);
const created: string[] = [];
let agentId = "",
  agentKey = "",
  schemaKey = "";
let chatKey = "",
  asrKey = "",
  toolId = "",
  callerAgentKey = "";
test.describe.configure({ mode: "serial" });

async function admin(
  request: APIRequestContext,
  path: string,
  body?: unknown,
  method = "POST",
) {
  const session = await request.get("/admin/v1/auth/session");
  const csrf = (await session.json()).csrf_token;
  const response = await request.fetch("/admin/v1" + path, {
    method: body === undefined ? "GET" : method,
    headers: { "X-CSRF-Token": csrf, "Idempotency-Key": crypto.randomUUID() },
    ...(body === undefined ? {} : { data: body }),
  });
  expect(response.ok(), `${path}: ${await response.text()}`).toBeTruthy();
  return response.json();
}

async function config(
  request: APIRequestContext,
  kind: string,
  key: string,
  document: unknown,
  publish = true,
) {
  const c = await admin(request, "/configs", {
    kind,
    config_key: key,
    name: "Contract UI " + key,
  });
  created.push(c.id);
  const v = await admin(request, `/configs/${c.id}/versions`, {
    version_key: "1.0.0",
    document,
  });
  if (publish) {
    const check = await admin(
      request,
      `/configs/${c.id}/versions/${v.id}/validate`,
      {},
    );
    expect(check.valid).toBeTruthy();
    await admin(request, `/configs/${c.id}/versions/${v.id}/publish`, {
      expected_version: v.version,
      validated_digest: check.digest,
    });
  }
  return c;
}

test.beforeAll(async ({ browser }) => {
  const context = await browser.newContext({
    baseURL: process.env.IRIS_TEST_URL || "http://127.0.0.1:8080",
    storageState: "../.run/browser-auth.json",
  });
  const request = context.request;
  chatKey = "contract-ui-chat-" + stamp;
  asrKey = "contract-ui-asr-" + stamp;
  schemaKey = "contract-ui-schema-" + stamp;
  agentKey = "contract-ui-agent-" + stamp;
  const result = {
    status: "completed",
    reply: "结构化结果请查收",
    result: { product_model: "X200", resolution: "pending" },
  };
  await config(request, "model", chatKey, {
    provider: "mock",
    script: [
      {
        role: "assistant",
        tool_calls: [
          {
            id: "json-response",
            type: "function",
            function: { name: "respond", arguments: JSON.stringify(result) },
          },
        ],
      },
    ],
  });
  await config(request, "model", asrKey, {
    provider: "mock-asr",
    transcript: "X200 无法开机",
  });

  agentId = (
    await config(
      request,
      "agent",
      agentKey,
      {
        instructions: "返回结构化售后信息",
        model: chatKey,
        reply_instructions: "自然、准确",
        tools: [],
        skills: [],
      },
      false,
    )
  ).id;
  toolId = (
    await config(
      request,
      "tool",
      "contract-ui-tool-" + stamp,
      {
        name: "external_query",
        description: "由调用方查询",
        execution_mode: "caller",
        effect: "read",
        input_schema: { type: "object" },
      },
      false,
    )
  ).id;
  const callerTool = "contract-ui-caller-" + stamp;
  await config(request, "tool", callerTool, {
    name: "caller_query",
    description: "调用方查询",
    execution_mode: "caller",
    effect: "read",
    input_schema: { type: "object" },
  });
  const callerModel = "contract-ui-caller-model-" + stamp;
  await config(request, "model", callerModel, {
    provider: "mock",
    stream_script: [
      { delay_ms: 300, delta: { content: "工具回填后" } },
      { delay_ms: 1100, delta: { content: "的流式" } },
      { delay_ms: 1100, delta: { content: "答复" } },
    ],
    script: [
      {
        role: "assistant",
        tool_calls: [
          {
            id: "first",
            type: "function",
            function: { name: "caller_query", arguments: "{}" },
          },
        ],
      },
      {
        role: "assistant",
        tool_calls: [
          {
            id: "final",
            type: "function",
            function: {
              name: "respond",
              arguments: JSON.stringify({
                status: "completed",
                reply: "工具回填后的流式答复",
              }),
            },
          },
        ],
      },
    ],
  });
  callerAgentKey = "contract-ui-caller-agent-" + stamp;
  await config(request, "agent", callerAgentKey, {
    instructions: "caller stream",
    model: callerModel,
    builtin_tools: ["respond"],
    tools: [callerTool],
  });
  await context.close();
});

test.afterAll(async ({ browser }) => {
  const context = await browser.newContext({
    baseURL: process.env.IRIS_TEST_URL || "http://127.0.0.1:8080",
    storageState: "../.run/browser-auth.json",
  });
  for (const id of created.reverse()) {
    const c = await admin(context.request, "/configs/" + id);
    await admin(
      context.request,
      "/configs/" + id,
      { expected_version: c.version, status: "inactive" },
      "PATCH",
    );
  }
  await context.close();
});

test("Agent 模型按用途筛选，独立配置发言风格与业务 Schema", async ({
  page,
}) => {
  await page.goto("/console/configs?id=" + agentId);
  await page.getByRole("tab", { name: "高级", exact: true }).click();
  const chat = page.getByLabel("对话模型", { exact: true });
  const asr = page.getByLabel("语音转写模型", { exact: true });
  await expect(chat).toBeVisible();
  await expect(chat.locator(`option[value="${chatKey}"]`)).toHaveCount(1);
  await expect(chat.locator(`option[value="${asrKey}"]`)).toHaveCount(0);
  await expect(asr.locator(`option[value="${asrKey}"]`)).toHaveCount(1);
  await expect(asr.locator(`option[value="${chatKey}"]`)).toHaveCount(0);
  await expect(
    page.getByText("创建沙箱工单（服务端执行）", { exact: true }),
  ).toHaveCount(0);
  await asr.selectOption(asrKey);
  await page
    .getByLabel("发言风格", { exact: true })
    .fill("自然、简洁，同时提供业务数据");
  await page.getByLabel("JSON返回", { exact: true }).check();
  await page.getByText("约束 JSON 字段（可选）", { exact: true }).click();
  await page.getByLabel("JSON Schema", { exact: true }).fill(
    JSON.stringify({
      type: "object",
      required: ["product_model"],
      properties: {
        product_model: { type: "string" },
        resolution: { type: "string" },
      },
    }),
  );
  await page.getByLabel("JSON Schema", { exact: true }).press("Tab");
  await page.getByRole("button", { name: "保存草稿", exact: true }).click();
  await expect(page.getByRole("status")).toContainText("草稿已保存");
  await page.getByRole("button", { name: "检查并发布", exact: true }).click();
  await expect(page.getByRole("status")).toContainText("版本已发布");
  await page.screenshot({
    path: "../.run/screenshots/agent-output-contract.png",
    fullPage: true,
  });
});

test("工具表单允许 HTTP、Java 与调用方执行", async ({ page }) => {
  await page.goto("/console/configs?id=" + toolId);
  const select = page.getByLabel("执行方式", { exact: true });
  await expect(select.locator('option[value="http"]')).toHaveCount(1);
  await expect(select.locator('option[value="java"]')).toHaveCount(1);
  await expect(select.locator('option[value="caller"]')).toHaveCount(1);
  await select.selectOption("http");
  await expect(page.getByLabel("HTTPS 地址", { exact: true })).toBeVisible();
  await page
    .getByLabel("HTTPS 地址", { exact: true })
    .fill("https://iris-tool-fixture:8443/tickets");
  await expect(page.getByLabel("HTTP 方法", { exact: true })).toBeVisible();
  await page.getByRole("button", { name: "保存草稿", exact: true }).click();
  await page.getByRole("button", { name: "校验配置", exact: true }).click();
  await expect(page.getByText("✓ 校验通过", { exact: true })).toBeVisible();
  await page.getByRole("button", { name: "发布版本", exact: true }).click();
  await expect(page.getByRole("status")).toContainText("版本已发布");
});

test("caller 回填后体验台重新订阅原 Run 的 SSE", async ({ page }) => {
  let subscriptions = 0;
  page.on("request", (r) => {
    if (/\/admin\/v1\/runs\/[^/]+\/stream$/.test(r.url())) subscriptions++;
  });
  await page.goto("/console/playground");
  await page
    .getByLabel("对话 Agent", { exact: true })
    .selectOption(callerAgentKey);
  const simulation = page.getByRole("checkbox", { name: "模拟业务工具" });
  await expect(simulation).not.toBeChecked();
  await simulation.check();
  await page.getByLabel("消息内容", { exact: true }).fill("验证回填后的 SSE");
  await page.getByRole("button", { name: "发送", exact: true }).click();
  await expect(
    page.getByRole("button", { name: "模拟成功", exact: true }),
  ).toBeVisible();
  await page.reload();
  await expect(simulation).toBeChecked();
  await expect(simulation).toBeDisabled();
  await page.getByLabel("模拟结果 JSON").fill('{"verified":true}');
  await page.getByRole("button", { name: "模拟成功", exact: true }).click();
  await expect.poll(() => subscriptions).toBeGreaterThanOrEqual(2);
  await expect(page.getByTestId("streaming-reply")).toContainText("工具回填后");
  await expect(page.locator(".message.assistant")).toContainText(
    "工具回填后的流式答复",
  );
  await expect(page.getByTestId("streaming-reply")).toHaveCount(0);
});

test("体验台同时展示文字回复与 JSON 业务数据", async ({ page }) => {
  await page.goto("/console/playground");
  await page.getByLabel("对话 Agent", { exact: true }).selectOption(agentKey);
  await page.getByLabel("消息内容", { exact: true }).fill("返回设备信息");
  await page.getByRole("button", { name: "发送", exact: true }).click();
  await expect(page.locator(".message.assistant")).toContainText(
    "结构化结果请查收",
  );
  await expect(page.getByTestId("json-result")).toContainText(
    '"product_model": "X200"',
  );
  await expect(page.getByTestId("json-result")).toContainText(
    '"resolution": "pending"',
  );
  await page.screenshot({
    path: "../.run/screenshots/playground-json-result.png",
    fullPage: true,
  });
});
