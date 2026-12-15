import { test, expect, APIRequestContext } from "@playwright/test";
import { randomUUID } from "node:crypto";

const created: string[] = [];
async function admin(
  request: APIRequestContext,
  path: string,
  data: any,
  method = "POST",
) {
  const auth = await (await request.get("/admin/v1/auth/session")).json();
  const r = await request.fetch("/admin/v1" + path, {
    method,
    data,
    headers: {
      "X-CSRF-Token": auth.csrf_token,
      "Idempotency-Key": randomUUID(),
    },
  });
  expect(r.ok(), await r.text()).toBeTruthy();
  return r.json();
}
async function execute(request: APIRequestContext, body: any) {
  const accepted = await admin(request, "/playground/runs", body);
  let detail: any;
  await expect
    .poll(async () => {
      detail = await (
        await request.get("/admin/v1/runs/" + accepted.run_id)
      ).json();
      return detail.status;
    })
    .toBe("completed");
  return detail;
}
async function config(request: APIRequestContext, kind: string, document: any) {
  const c = await admin(request, "/configs", {
    kind,
    config_key: "ui-history-" + randomUUID(),
    name: "History " + kind,
  });
  created.push(c.id);
  const v = await admin(request, `/configs/${c.id}/versions`, {
    version_key: "1",
    document,
  });
  const checked = await admin(
    request,
    `/configs/${c.id}/versions/${v.id}/validate`,
    {},
  );
  expect(checked.valid).toBeTruthy();
  await admin(request, `/configs/${c.id}/versions/${v.id}/publish`, {
    expected_version: v.version,
    validated_digest: checked.digest,
  });
  return c;
}
test.afterEach(async ({ request }) => {
  for (const id of created.splice(0).reverse()) {
    const c = await (await request.get("/admin/v1/configs/" + id)).json();
    await admin(
      request,
      "/configs/" + id,
      { expected_version: c.version, status: "inactive" },
      "PATCH",
    );
  }
});

test("从历史搜索恢复群聊，刷新页面保留同一会话并继续，而非新建或重放", async ({
  page,
  request,
}) => {
  const title = "历史续聊-" + randomUUID().slice(0, 8);
  const a = await execute(request, {
    agent: "mock-agent",
    messages: [
      {
        sender_id: "alice",
        sender_name: "小林",
        content: title + "：我的型号是 X200",
      },
    ],
  });
  await admin(request, `/sessions/${a.session_id}/delivery-receipts`, {
    reply_id: a.output.reply_id,
    status: "delivered",
  });
  const b = await execute(request, {
    session_id: a.session_id,
    messages: [
      { sender_id: "bob", sender_name: "老周", content: "我的是 X300" },
    ],
  });
  await admin(request, `/sessions/${a.session_id}/delivery-receipts`, {
    reply_id: b.output.reply_id,
    status: "delivered",
  });
  await page.goto("/console/playground");
  await page.getByRole("button", { name: "历史会话", exact: true }).click();
  await page.getByLabel("搜索历史会话", { exact: true }).fill(title);
  const searching = page.waitForResponse(
    (r) =>
      r.url().includes("/admin/v1/sessions?") &&
      new URL(r.url()).searchParams.get("q") === title,
  );
  await page.getByRole("button", { name: "搜索", exact: true }).click();
  const searchResult = await searching;
  expect(searchResult.ok(), await searchResult.text()).toBeTruthy();
  expect((await searchResult.json()).items.map((s: any) => s.id)).toEqual([
    a.session_id,
  ]);
  await expect(page.locator(".session-list .session-item")).toHaveCount(1);
  await page.locator(`[data-session-id="${a.session_id}"]`).click();
  await expect(page).toHaveURL(new RegExp("session=" + a.session_id));
  await expect(page.locator(".message.user")).toHaveCount(2);
  await expect(page.locator(".message.assistant")).toHaveCount(2);
  await expect(page.locator(".message.user").first()).toContainText("小林");
  await expect(page.locator(".message.user").last()).toContainText("老周");
  await page.reload();
  await expect(page.locator(".message.assistant")).toHaveCount(2);
  const before = await (
    await request.get(`/admin/v1/sessions/${a.session_id}/runs`)
  ).json();
  expect(before.items).toHaveLength(2);
  await page
    .getByRole("button", { name: "参与者与补充内容", exact: true })
    .click();
  await page.getByLabel("参与者 ID", { exact: true }).fill("alice");
  await page.getByLabel("参与者名称", { exact: true }).fill("小林");
  await page.getByRole("button", { name: "完成", exact: true }).click();
  await page.getByLabel("消息内容", { exact: true }).fill("恢复后接着交流");
  await page.getByRole("button", { name: "发送", exact: true }).click();
  await expect(page.locator(".message.assistant")).toHaveCount(3);
  await expect(page).toHaveURL(new RegExp("session=" + a.session_id));
  const after = await (
    await request.get(`/admin/v1/sessions/${a.session_id}/runs`)
  ).json();
  expect(after.items.map((r: any) => r.run_seq)).toEqual([1, 2, 3]);
  await page.getByRole("button", { name: "新会话", exact: true }).click();
  await expect(page.locator(".message")).toHaveCount(0);
  await expect(page).not.toHaveURL(/session=/);
  await page.goBack();
  await expect(page.locator(".message.assistant")).toHaveCount(3);
  await page.goForward();
  await expect(page.locator(".message")).toHaveCount(0);
});

test("恢复超过一页的消息，不截断第 100 条之后的历史，手机仍能打开历史入口", async ({
  page,
  request,
}) => {
  const s = await admin(request, "/sessions", { agent: "mock-agent" });
  await admin(request, `/sessions/${s.session_id}/messages`, {
    messages: Array.from({ length: 105 }, (_, i) => ({
      sender_id: "archiver",
      content: "归档消息-" + (i + 1),
    })),
  });
  await page.goto("/console/playground?session=" + s.session_id);
  await expect(page.locator(".message.user")).toHaveCount(105);
  await expect(page.locator(".message.user").last()).toContainText(
    "归档消息-105",
  );
  expect(
    (
      await (
        await request.get(`/admin/v1/sessions/${s.session_id}/runs`)
      ).json()
    ).items,
  ).toEqual([]);
  await page.setViewportSize({ width: 390, height: 844 });
  await page.getByRole("button", { name: "历史会话", exact: true }).click();
  await expect(page.getByLabel("搜索历史会话", { exact: true })).toBeVisible();
  expect(
    await page.evaluate(
      () => document.documentElement.scrollWidth <= innerWidth,
    ),
  ).toBeTruthy();
});

test("历史恢复保留事实与 JSON，展示人工实际交付内容，查看不会伪造交付回执", async ({
  page,
  request,
}) => {
  const model = await config(request, "model", {
    provider: "mock",
    script: [
      {
        role: "assistant",
        tool_calls: [
          {
            id: "memory",
            type: "function",
            function: {
              name: "write_memory",
              arguments: JSON.stringify({
                updates: [
                  { subject: "member-7", key: "product_model", value: "X300" },
                ],
              }),
            },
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
                reply: "历史原始回复",
                result: { product_model: "X300" },
              }),
            },
          },
        ],
      },
    ],
  });
  const agent = await config(request, "agent", {
    instructions: "历史恢复测试 {{memory}} {{participants}} {{prior_results}}",
    output_format: "json",
    builtin_tools: ["write_memory", "respond"],
    model: model.config_key,
  });
  const original = await execute(request, {
    agent: agent.config_key,
    messages: [
      { sender_id: "member-7", sender_name: "王工", content: "历史数据 X300" },
    ],
  });
  const s = original.session_id;
  const before = await (await request.get("/admin/v1/sessions/" + s)).json();
  await page.goto("/console/playground?session=" + s);
  await expect(page.locator(".message.assistant")).toContainText(
    "历史原始回复",
  );
  await expect(page.getByTestId("json-result")).toContainText(
    '"product_model": "X300"',
  );
  await page.getByRole("button", { name: "运行详情", exact: true }).click();
  await expect(page.locator(".inspector")).toContainText("X300");
  await expect(page.locator(".message.assistant")).toContainText("未确认交付");
  const after = await (await request.get("/admin/v1/sessions/" + s)).json();
  expect(after.version).toBe(before.version);
  expect(
    (
      await (await request.get(`/admin/v1/sessions/${s}/messages`)).json()
    ).items.filter((m: any) => m.actor === "assistant"),
  ).toHaveLength(0);
  await admin(request, `/sessions/${s}/delivery-receipts`, {
    reply_id: original.output.reply_id,
    status: "edited",
    content: "人工修改后的实际回复",
  });
  await page.reload();
  await expect(page.locator(".message.assistant")).toHaveCount(1);
  await expect(page.locator(".message.assistant")).toContainText(
    "人工修改后的实际回复",
  );
  await expect(page.locator(".message.assistant")).not.toContainText(
    "历史原始回复",
  );
  await expect(page.getByTestId("json-result")).toHaveCount(1);
});
