import { test, expect } from "@playwright/test";
import { existsSync, readFileSync } from "node:fs";
import { resolve } from "node:path";

test("百炼模型已发布、页面校验探测和知识库检索回读", async ({
  page,
  request,
}) => {
  test.setTimeout(120000);
  const root = resolve(import.meta.dirname, "../..");
  const probesFile = resolve(root, ".run/bailian-probes.json");
  const reportFile = resolve(
    root,
    process.env.IRIS_KNOWLEDGE_TEST_DIR || ".run/bailian",
    "report.json",
  );
  test.skip(
    !existsSync(probesFile) || !existsSync(reportFile),
    "需要本机百炼探测记录和知识库联调数据",
  );
  const probes = JSON.parse(readFileSync(probesFile, "utf8"));
  for (const name of ["bailian-embedding", "bailian-rerank"]) {
    const item = probes[name];
    await page.goto("/console/configs?id=" + item.config_id);
    await expect(
      page.getByRole("heading", { name, exact: true }),
    ).toBeVisible();
    await expect(page.locator(".editor-top")).toContainText("已发布");
    await page.getByRole("button", { name: "校验配置", exact: true }).click();
    await expect(page.locator(".validation")).toContainText("校验通过");
    const response = page.waitForResponse(
      (r) =>
        r.url().endsWith(`/versions/${item.version_id}/probe`) &&
        r.request().method() === "POST",
    );
    await page.getByRole("button", { name: "探测连接", exact: true }).click();
    const result = await response;
    expect(result.ok()).toBeTruthy();
    expect((await result.json()).connected).toBe(true);
    await expect(page.locator(".detail-pre")).toContainText(
      '"connected": true',
    );
  }
  // The live workspace URL is operator configuration, not a necessary report artifact.
  await page.screenshot({
    path: resolve(root, "docs/assets/bailian-model.jpg"),
    fullPage: true,
    mask: [page.getByLabel("API 地址", { exact: true })],
  });
  const report = JSON.parse(readFileSync(reportFile, "utf8"));
  const kb = (
    await (await request.get("/admin/v1/knowledge")).json()
  ).items.find((item: any) => item.id === report.fixtures.knowledge_id);
  expect(kb).toBeTruthy();
  await page.goto("/console/knowledge");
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
  await expect(page.locator(".knowledge-source")).toContainText(
    "已读当前文档版本的全部分段",
  );
  await page.screenshot({
    path: resolve(root, "docs/assets/bailian-knowledge.jpg"),
    fullPage: true,
  });
});
