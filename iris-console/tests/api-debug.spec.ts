import {
  test,
  expect,
  type APIRequestContext,
  type Request,
} from "@playwright/test";
import { randomUUID } from "node:crypto";
import { readFileSync } from "node:fs";
import { resolve } from "node:path";

const key = readFileSync(
  resolve(import.meta.dirname, "../../.secrets/iris-api-key"),
  "utf8",
).trim();

async function admin(
  request: APIRequestContext,
  path: string,
  data: any,
  method = "POST",
) {
  const auth = await (await request.get("/admin/v1/auth/session")).json();
  const response = await request.fetch("/admin/v1" + path, {
    method,
    data,
    headers: {
      "X-CSRF-Token": auth.csrf_token,
      "Idempotency-Key": randomUUID(),
    },
  });
  expect(response.ok(), path).toBeTruthy();
  return response.json();
}

async function config(
  request: APIRequestContext,
  ids: string[],
  kind: string,
  document: any,
) {
  const item = await admin(request, "/configs", {
    kind,
    config_key: "ui-api-debug-" + randomUUID(),
    name: "API 调试验收 " + kind,
  });
  ids.push(item.id);
  const version = await admin(request, `/configs/${item.id}/versions`, {
    version_key: "1",
    document,
  });
  const checked = await admin(
    request,
    `/configs/${item.id}/versions/${version.id}/validate`,
    {},
  );
  expect(checked.valid).toBe(true);
  await admin(request, `/configs/${item.id}/versions/${version.id}/publish`, {
    expected_version: version.version,
    validated_digest: checked.digest,
  });
  return item.config_key;
}

async function agent(
  request: APIRequestContext,
  ids: string[],
  script: any[],
  delay = 0,
  extra: any = {},
) {
  const model = await config(request, ids, "model", {
    provider: "mock",
    model_id: "api-debug-test",
    script,
    delay_ms: delay,
  });
  return config(request, ids, "agent", { model, ...extra });
}

async function cleanup(request: APIRequestContext, ids: string[]) {
  for (const id of ids.reverse()) {
    const current = await (await request.get("/admin/v1/configs/" + id)).json();
    await admin(
      request,
      "/configs/" + id,
      { expected_version: current.version, status: "inactive" },
      "PATCH",
    );
  }
}

test("应用 Key 鉴权、请求拼接和换人续聊，不借用管理 Cookie 或留存密钥", async ({
  page,
  request,
}) => {
  const ids: string[] = [],
    posts: Request[] = [];
  page.on("request", (req) => {
    if (req.url().endsWith("/api/v1/runs") && req.method() === "POST")
      posts.push(req);
  });
  try {
    const selected = await agent(
      request,
      ids,
      [
        { role: "assistant", content: "第一轮调试完成" },
        { role: "assistant", content: "第二轮调试完成" },
      ],
      0,
      { instructions: "{{context}}" },
    );
    await page.setViewportSize({ width: 1024, height: 600 });
    await page.goto("/console/api-debug");
    await expect(
      page.getByRole("button", { name: "发起调用", exact: true }),
    ).toBeInViewport({ ratio: 1 });
    await page.getByLabel("Agent 接入标识", { exact: true }).fill(selected);
    await page
      .getByLabel("应用 API Key", { exact: true })
      .fill("invalid-debug-key");
    await page.getByText(/^参与者与输入方式/).click();
    await page.getByLabel("sender_id", { exact: true }).fill("alice");
    await page.getByLabel("显示名 name", { exact: true }).fill("张三");
    await page.getByLabel("发言", { exact: true }).fill("第一条平台调试消息");
    await page.getByText("补充参数与消息编号", { exact: true }).click();
    await page
      .getByLabel("context JSON", { exact: true })
      .fill('{"product_code":"X200"}');
    await page
      .getByLabel("execution_context JSON", { exact: true })
      .fill('{"subject_id":"platform-alice","scope_ref":"HIDDEN_SCOPE_A"}');
    await page.getByRole("button", { name: "请求 JSON", exact: true }).click();
    await expect(page.getByTestId("debug-request-preview")).toContainText(
      '"sender_name": "张三"',
    );
    await page.getByRole("button", { name: "发起调用", exact: true }).click();
    await expect(page.getByRole("alert")).toContainText("HTTP 401");
    await expect(
      page.getByRole("heading", { name: "API 调试", exact: true }),
    ).toBeVisible();
    await page.getByLabel("应用 API Key", { exact: true }).fill(key);
    await page.getByRole("button", { name: "返回填写", exact: true }).click();
    await page.getByRole("button", { name: "发起调用", exact: true }).click();
    await expect(page.locator(".debug-reply").first()).toContainText(
      "第一轮调试完成",
    );
    await expect(page.locator(".debug-reply").first()).toContainText(
      "已登记本页展示",
    );
    await expect(
      page.getByRole("button", { name: "填写下一轮", exact: true }),
    ).toBeEnabled();
    const session = await page
      .getByLabel("Session ID", { exact: true })
      .inputValue();
    expect(session.startsWith("sess_")).toBe(true);
    const firstBody = posts[1].postDataJSON();
    expect(firstBody.messages[0]).toMatchObject({
      sender_id: "alice",
      sender_name: "张三",
      content: "第一条平台调试消息",
    });
    expect(firstBody.execution_context.scope_ref).toBe("HIDDEN_SCOPE_A");
    await page.getByRole("button", { name: "填写下一轮", exact: true }).click();
    await expect(page.getByLabel("发言", { exact: true })).toBeFocused();
    await page.getByText(/^参与者与输入方式/).click();
    await page.getByLabel("sender_id", { exact: true }).fill("bob");
    await page.getByLabel("显示名 name", { exact: true }).fill("李四");
    await page.getByLabel("发言", { exact: true }).fill("第二条平台调试消息");
    await page
      .getByLabel("消息输入方式", { exact: true })
      .selectOption("batch");
    await page.getByLabel("messages JSON", { exact: true }).fill(
      JSON.stringify([
        {
          sender_id: "bob",
          sender_name: "李四",
          client_message_id: randomUUID(),
          content: [{ type: "text", text: "第二条平台调试消息" }],
        },
      ]),
    );
    await page.getByText(/^补充参数与消息编号/).click();
    await page
      .getByLabel("execution_context JSON", { exact: true })
      .fill('{"subject_id":"platform-bob","scope_ref":"HIDDEN_SCOPE_B"}');
    await page.getByRole("button", { name: "发送下一轮", exact: true }).click();
    await expect(page.locator(".debug-reply").first()).toContainText(
      "第二轮调试完成",
    );
    await expect(page.locator(".debug-reply").first()).toContainText(
      "已登记本页展示",
    );
    expect(posts[2].postDataJSON().session_id).toBe(session);
    expect(posts[2].postDataJSON().agent).toBeUndefined();
    expect(posts[2].postDataJSON().messages).toHaveLength(1);
    expect(posts[2].postDataJSON().messages[0].sender_id).toBe("bob");
    expect(posts[2].postDataJSON().messages[0].content[0].text).toBe(
      "第二条平台调试消息",
    );
    for (const post of posts)
      expect((await post.allHeaders()).cookie).toBeUndefined();
    const runId = await page
      .getByTestId("debug-round")
      .first()
      .locator(".debug-identifiers")
      .innerText();
    const rounds = await (
      await request.get("/admin/v1/runs/" + runId.split("\n")[1] + "/rounds")
    ).json();
    expect(JSON.stringify(rounds)).toContain("第一条平台调试消息");
    expect(JSON.stringify(rounds)).not.toContain("HIDDEN_SCOPE_");
    expect(
      (await page.locator("pre").allTextContents()).join("").includes(key),
      "Key must stay out of records",
    ).toBe(false);
    expect(
      await page.evaluate(
        (k) => JSON.stringify([localStorage, sessionStorage]).includes(k),
        key,
      ),
    ).toBe(false);
    await page.setViewportSize({ width: 390, height: 844 });
    expect(
      await page.evaluate(
        () => document.documentElement.scrollWidth <= innerWidth,
      ),
    ).toBe(true);
    await page.screenshot({
      path: "../.run/api-debug/mobile.png",
      fullPage: true,
    });
    await page.reload();
    await expect(page.getByLabel("应用 API Key", { exact: true })).toHaveValue(
      "",
    );
    await expect(page.getByTestId("debug-round")).toHaveCount(0);
  } finally {
    await cleanup(request, ids);
  }
});

test("阻塞到期可同键重试和续查；异步自动查询停止后不再轮询，展示 JSON", async ({
  page,
  request,
}) => {
  const ids: string[] = [],
    posts: Request[] = [],
    gets: string[] = [];
  page.on("request", (req) => {
    if (req.url().endsWith("/api/v1/runs") && req.method() === "POST")
      posts.push(req);
    if (/\/api\/v1\/runs\/run_[^/]+$/.test(req.url()) && req.method() === "GET")
      gets.push(req.url());
  });
  try {
    const selected = await agent(
      request,
      ids,
      [{ role: "assistant", content: '{"ok":true,"product":"P001"}' }],
      2200,
      { output_format: "json" },
    );
    await page.goto("/console/api-debug");
    await page.getByLabel("应用 API Key", { exact: true }).fill(key);
    await page.getByLabel("Agent 接入标识", { exact: true }).fill(selected);
    await page.getByLabel("发言", { exact: true }).fill("等待超时测试");
    await page.getByText("等待时间与交付回执", { exact: true }).click();
    await page.getByLabel("使用服务默认等待时间", { exact: true }).uncheck();
    await page.getByLabel("等待秒数", { exact: true }).fill("1");
    const initial = page.waitForResponse(
      (r) =>
        r.url().endsWith("/api/v1/runs") && r.request().method() === "POST",
    );
    await page.getByRole("button", { name: "发起调用", exact: true }).click();
    const response = await initial;
    expect(response.status()).toBe(202);
    const original = await response.json();
    await expect(
      page.getByRole("button", { name: "继续查询原 Run", exact: true }),
    ).toBeEnabled();
    await page.getByRole("button", { name: "重试原提交", exact: true }).click();
    await expect(
      page.getByRole("button", { name: "重试原提交", exact: true }),
    ).toBeEnabled();
    if (
      await page
        .getByRole("button", { name: "继续查询原 Run", exact: true })
        .count()
    )
      await page
        .getByRole("button", { name: "继续查询原 Run", exact: true })
        .click();
    await expect(page.locator(".debug-result").first()).toContainText(
      '"product": "P001"',
    );
    expect(posts[0].postDataJSON()).toEqual(posts[1].postDataJSON());
    expect(posts[0].headers()["idempotency-key"]).toBe(
      posts[1].headers()["idempotency-key"],
    );
    expect(
      (await (await request.get("/admin/v1/runs/" + original.run_id)).json())
        .model_calls,
    ).toBe(1);
    await page.getByRole("button", { name: "填写下一轮", exact: true }).click();
    await page.getByLabel("异步查询", { exact: true }).check();
    await page.getByLabel("发言", { exact: true }).fill("异步下一轮");
    const firstPoll = page.waitForResponse(
      (r) =>
        /\/api\/v1\/runs\/run_[^/]+$/.test(r.url()) &&
        r.request().method() === "GET",
    );
    await page.getByRole("button", { name: "发送下一轮", exact: true }).click();
    await firstPoll;
    await page
      .getByRole("button", { name: "停止本页等待", exact: true })
      .click();
    await expect(page.getByRole("alert")).toContainText("不会取消");
    const paused = gets.length;
    await page.waitForTimeout(1200);
    expect(gets.length).toBe(paused);
    await page
      .getByRole("button", { name: "继续查询原 Run", exact: true })
      .click();
    await expect(page.locator(".debug-result")).toHaveCount(2);
    await expect(
      page.getByRole("button", { name: "填写下一轮", exact: true }),
    ).toBeEnabled();
    expect(posts[2].headers().prefer).toBe("respond-async");
    expect(posts[2].postDataJSON().session_id).toBe(original.session_id);
    expect(gets.length).toBeGreaterThan(0);
    const finished = gets.length;
    await page.waitForTimeout(1200);
    expect(gets.length).toBe(finished);
  } finally {
    await cleanup(request, ids);
  }
});

test("caller 认领与真实结果回填继续原 Run，执行令牌不进入记录", async ({
  page,
  request,
}) => {
  const ids: string[] = [];
  let claimedToken = "";
  page.on("response", async (response) => {
    if (response.url().endsWith("/claim") && response.ok())
      claimedToken = (await response.json()).execution_token;
  });
  try {
    const tool = await config(request, ids, "tool", {
      name: "platform_lookup",
      description: "隔离调试查询",
      execution_mode: "caller",
      effect: "read",
      input_schema: { type: "object" },
      output_schema: {
        type: "object",
        required: ["ok"],
        properties: { ok: { type: "boolean" } },
      },
    });
    const selected = await agent(
      request,
      ids,
      [
        {
          role: "assistant",
          tool_calls: [
            {
              id: "fixture",
              type: "function",
              function: {
                name: "platform_lookup",
                arguments: '{"query":"test"}',
              },
            },
          ],
        },
        {
          role: "assistant",
          tool_calls: [
            {
              id: "fixture2",
              type: "function",
              function: {
                name: "respond",
                arguments:
                  '{"status":"completed","reply":"已拿到平台结果","result":{"record_id":"TEST-001"}}',
              },
            },
          ],
        },
      ],
      0,
      { tools: [tool], output_format: "json" },
    );
    await page.goto("/console/api-debug");
    await page.getByLabel("应用 API Key", { exact: true }).fill(key);
    await page.getByLabel("Agent 接入标识", { exact: true }).fill(selected);
    await page.getByLabel("发言", { exact: true }).fill("查询测试资料");
    await page.getByText("补充参数与消息编号", { exact: true }).click();
    await page
      .getByLabel("execution_context JSON", { exact: true })
      .fill('{"subject_id":"platform-user","scope_ref":"scope-debug"}');
    await page.getByRole("button", { name: "发起调用", exact: true }).click();
    await expect(
      page.getByRole("button", { name: "认领动作", exact: true }),
    ).toBeEnabled();
    const session = await page
      .getByLabel("Session ID", { exact: true })
      .inputValue();
    await page.getByRole("button", { name: "认领动作", exact: true }).click();
    await expect(
      page.getByRole("button", { name: "回填实际结果并继续", exact: true }),
    ).toBeEnabled();
    await page
      .getByRole("textbox", { name: /^工具结果 / })
      .fill('{"ok":true,"record_id":"TEST-001"}');
    await page
      .getByRole("button", { name: "回填实际结果并继续", exact: true })
      .click();
    await expect(page.locator(".debug-reply")).toContainText("已拿到平台结果");
    await expect(page.locator(".debug-reply")).toContainText("已登记本页展示");
    await expect(page.locator(".debug-result")).toContainText("TEST-001");
    await expect(page.getByLabel("Session ID", { exact: true })).toHaveValue(
      session,
    );
    expect(claimedToken.length > 10).toBe(true);
    expect(
      (await page.locator("pre").allTextContents())
        .join("")
        .includes(claimedToken),
      "Claim tokens must stay out of records",
    ).toBe(false);
    const runId = (await page.locator(".debug-identifiers").innerText()).split(
      "\n",
    )[1];
    const detail = await (await request.get("/admin/v1/runs/" + runId)).json();
    expect(detail.actions).toHaveLength(1);
    expect(detail.actions[0].status).toBe("succeeded");
    expect(detail.actions[0].execution_context.attributes.scope_ref).toBe(
      "scope-debug",
    );
  } finally {
    await cleanup(request, ids);
  }
});
