import { test, expect } from "@playwright/test";
test("已完成的会话不再持续轮询运行记录", async ({ page }) => {
  await page.goto("/console/playground");
  await page
    .getByLabel("对话 Agent", { exact: true })
    .selectOption("mock-agent");
  await page.getByLabel("消息内容", { exact: true }).fill("验证完成后停止轮询");
  await page.getByRole("button", { name: "发送", exact: true }).click();
  await expect(page.locator(".message.assistant")).toContainText("Mock 已收到");
  let requests = 0;
  page.on("request", (request) => {
    if (/\/admin\/v1\/runs\/run_[^/?]+$/.test(request.url())) requests++;
  });
  await page.waitForTimeout(3900);
  expect(requests).toBe(0);
});
