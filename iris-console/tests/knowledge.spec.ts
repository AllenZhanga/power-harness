import { test, expect, type APIRequestContext } from "@playwright/test";
import { readFileSync } from "node:fs";
import { resolve } from "node:path";
import { randomUUID } from "node:crypto";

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
  expect(response.ok(), await response.text()).toBeTruthy();
  return response.json();
}

test("知识库页面真实检索、回读、CSV导入，以及Agent按需绑定和请求预览", async ({
  page,
  request,
}) => {
  test.setTimeout(120000);
  const report = JSON.parse(
    readFileSync(
      resolve(import.meta.dirname, "../../.run/knowledge/report.json"),
      "utf8",
    ),
  );
  const kb = (
    await (await request.get("/admin/v1/knowledge")).json()
  ).items.find((k: any) => k.id === report.fixtures.knowledge_id);
  expect(kb).toBeTruthy();
  await page.goto("/console/knowledge");
  await expect(
    page.getByRole("heading", { name: "知识库", exact: true }),
  ).toBeVisible();
  await expect(
    page.getByRole("button", { name: "新建知识库", exact: true }),
  ).toBeVisible();
  await page.locator(".knowledge-entry").filter({ hasText: kb.name }).click();
  await page.getByRole("tab", { name: "检索调试", exact: true }).click();
  await page.getByLabel("知识库查询").fill("X200上门检查费用");
  await page.getByRole("button", { name: "检索", exact: true }).click();
  await expect(page.locator(".knowledge-hit").first()).toContainText("80", {
    timeout: 30000,
  });
  await page
    .locator(".knowledge-hit")
    .first()
    .getByRole("button", { name: "回读原文与相邻内容" })
    .click();
  await expect(page.locator(".knowledge-source")).toContainText("费用规则");
  await page.getByRole("button", { name: "关闭原文回读", exact: true }).click();
  await page.getByRole("tab", { name: "文档", exact: true }).click();
  await page.getByRole("button", { name: "导入资料", exact: true }).click();
  const uploadedName = "页面导入验收-" + randomUUID().slice(0, 8) + ".csv";
  await page.getByLabel("导入知识文档").setInputFiles({
    name: uploadedName,
    mimeType: "text/csv",
    buffer: Buffer.from(
      "型号,说明\nUIONLY,页面上传的资料需要实际建立索引\n",
      "utf8",
    ),
  });
  await page
    .getByRole("button", { name: "上传并建立索引", exact: true })
    .click();
  const row = page.getByRole("row").filter({ hasText: uploadedName });
  await expect(row).toContainText("可检索", { timeout: 60000 });
  await page.screenshot({
    path: resolve(import.meta.dirname, "../../docs/assets/knowledge.jpg"),
    fullPage: true,
  });
  const item = await admin(request, "/configs", {
    kind: "agent",
    config_key: "ui-kb-" + randomUUID(),
    name: "知识库绑定页面验收",
  });
  try {
    await admin(request, `/configs/${item.id}/versions`, {
      version_key: "1",
      document: {},
    });
    await page.goto("/console/configs?id=" + item.id);
    await page.getByRole("tab", { name: "能力", exact: true }).click();
    await page.getByLabel("知识库：" + kb.name, { exact: true }).check();
    await page.getByRole("button", { name: "检查并发布", exact: true }).click();
    await expect(page.getByRole("status")).toContainText("版本已发布");
    const saved = await (
      await request.get("/admin/v1/configs/" + item.id)
    ).json();
    const doc = saved.versions.find(
      (v: any) => v.id === saved.published_version_id,
    ).document;
    expect(doc.knowledge_bases).toEqual([kb.id]);
    const preview = await admin(request, "/config-previews/agent", {
      document: doc,
      input: "你好",
    });
    expect(preview.tools.map((t: any) => t.name)).toEqual([
      "search_knowledge",
      "read_knowledge",
    ]);
    expect(preview.tools[0].parameters.knowledge_ids).toEqual([kb.id]);
    const empty = await admin(request, "/config-previews/agent", {
      document: {},
      input: "你好",
    });
    expect(empty.tools).toEqual([]);
  } finally {
    const current = await (
      await request.get("/admin/v1/configs/" + item.id)
    ).json();
    await admin(
      request,
      "/configs/" + item.id,
      { expected_version: current.version, status: "inactive" },
      "PATCH",
    );
    const files = (
      await (await request.get(`/admin/v1/knowledge/${kb.id}/documents`)).json()
    ).items;
    const uploaded = files.find((d: any) => d.title === uploadedName);
    if (uploaded)
      await admin(
        request,
        `/knowledge/${kb.id}/documents/${uploaded.id}?expected_version=${uploaded.version}`,
        undefined,
        "DELETE",
      );
  }
});
