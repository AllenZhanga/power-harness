import { test, expect, APIRequestContext } from "@playwright/test";
import { randomUUID } from "node:crypto";
async function admin(
  request: APIRequestContext,
  path: string,
  data: any,
  method = "POST",
) {
  const session = await (await request.get("/admin/v1/auth/session")).json();
  const response = await request.fetch("/admin/v1" + path, {
    method,
    data,
    headers: {
      "X-CSRF-Token": session.csrf_token,
      "Idempotency-Key": randomUUID(),
    },
  });
  expect(response.ok(), await response.text()).toBeTruthy();
  return response.json();
}
test("空 Agent 无额外提示，运行变量和平台工具可独立选择", async ({
  page,
  request,
}) => {
  let id = "";
  try {
    await page.goto("/console/configs");
    await page.getByTestId("create-config").click();
    await page.getByLabel("显示名称", { exact: true }).fill("空配置与变量验收");
    const creating = page.waitForResponse(
      (r) =>
        r.url().endsWith("/admin/v1/configs") &&
        r.request().method() === "POST",
    );
    await page.getByTestId("confirm-create-config").click();
    id = (await (await creating).json()).id;
    await expect(page).toHaveURL(new RegExp("id=" + id));
    await expect(page.getByLabel("角色与身份", { exact: true })).toHaveValue(
      "",
    );
    await expect(page.getByLabel("提示词", { exact: true })).toHaveValue("");
    await page.getByRole("tab", { name: "输出与安全", exact: true }).click();
    await expect(page.getByLabel("文本返回", { exact: true })).toBeChecked();
    await expect(
      page.getByLabel("启用回复安全护栏", { exact: true }),
    ).not.toBeChecked();
    await page
      .getByRole("button", { name: "实际生效内容", exact: true })
      .click();
    await expect(page.getByTestId("effective-message-0")).toHaveText("你好");
    await page.getByRole("button", { name: "设置", exact: true }).click();
    await page.getByText("插入运行变量", { exact: true }).click();
    await page
      .getByRole("button", { name: "已保存的记忆", exact: false })
      .click();
    await page
      .getByLabel("固定变量 JSON", { exact: true })
      .fill('{"office":"上海"}');
    await page.getByLabel("固定变量 JSON", { exact: true }).press("Tab");
    await page.getByRole("tab", { name: "能力", exact: true }).click();
    await page.getByText("添加平台工具", { exact: true }).click();
    await page.getByLabel("保存记忆", { exact: true }).check();
    await page.getByRole("tab", { name: "高级", exact: true }).click();
    await page.getByLabel("对话模型", { exact: true }).selectOption("mock");
    await page.getByRole("button", { name: "检查并发布", exact: true }).click();
    await expect(page.getByRole("status")).toContainText("版本已发布");
    const cfg = await (await request.get("/admin/v1/configs/" + id)).json();
    const doc = cfg.versions.find(
      (v: any) => v.id === cfg.published_version_id,
    ).document;
    expect(doc.instructions).toContain("{{memory}}");
    expect(doc.builtin_tools).toEqual(["write_memory"]);
    expect(doc.variables).toEqual({ office: "上海" });
    expect(doc.harness).toBeUndefined();
    await page
      .getByRole("button", { name: "实际生效内容", exact: true })
      .click();
    await expect(page.locator(".prompt-source-list")).toContainText("memory");
    await page
      .getByRole("button", { name: "工具与 Skill", exact: true })
      .click();
    await expect(page.locator(".prompt-source-list")).toContainText(
      "write_memory",
    );
    await expect(page.locator(".prompt-source-list")).not.toContainText(
      "read_tool_result",
    );
  } finally {
    if (id) {
      const c = await (await request.get("/admin/v1/configs/" + id)).json();
      await admin(
        request,
        "/configs/" + id,
        { status: "inactive", expected_version: c.version },
        "PATCH",
      );
    }
  }
});
test("平台设置只列出可用模型并通过表单校验发布相同设置", async ({
  page,
  request,
}) => {
  const all = await (await request.get("/admin/v1/configs")).json();
  const platform = all.items.find(
    (c: any) => c.kind === "workspace" && c.config_key === "default",
  );
  const original = platform.published_document;
  await page.goto("/console/configs?kind=workspace&id=" + platform.id);
  await expect(page.getByTestId("create-config")).toHaveCount(0);
  await expect(
    page.getByRole("button", { name: "停用配置", exact: true }),
  ).toHaveCount(0);
  const active = all.items.filter(
    (c: any) =>
      c.kind === "model" &&
      c.status === "active" &&
      c.published_version_id &&
      c.model_type === "chat",
  );
  await expect(
    page.getByLabel("默认对话模型", { exact: true }).locator("option"),
  ).toHaveCount(active.length);
  await page.getByRole("button", { name: "新建版本", exact: true }).click();
  await page
    .getByLabel("新版本号", { exact: true })
    .fill("ui-platform-" + randomUUID().slice(0, 8));
  await expect(
    page.getByLabel("模型调用次数默认值", { exact: true }),
  ).toHaveValue(String(original.budget_defaults.max_model_calls));
  await page.getByRole("button", { name: "保存草稿", exact: true }).click();
  await page.getByRole("button", { name: "校验配置", exact: true }).click();
  await expect(page.getByText("✓ 校验通过", { exact: true })).toBeVisible();
  await page.getByRole("button", { name: "发布版本", exact: true }).click();
  await expect(page.getByRole("status")).toContainText("版本已发布");
  const saved = await (
    await request.get("/admin/v1/configs/" + platform.id)
  ).json();
  expect(
    saved.versions.find((v: any) => v.id === saved.published_version_id)
      .document,
  ).toEqual(original);
});
