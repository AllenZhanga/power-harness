import { test, expect } from "@playwright/test";

test("窄屏先显示列表，关闭弹窗恢复焦点，进入详情后返回保留筛选", async ({
  page,
}) => {
  await page.setViewportSize({ width: 1024, height: 700 });
  await page.goto("/console/configs?kind=agent");
  await expect(page.getByRole("button", { name: "打开导航" })).toBeVisible();
  await expect(page.locator(".resource-list")).toBeVisible();
  await expect(page.locator(".back-to-list")).toHaveCount(0);
  const trigger = page.getByTestId("create-config");
  await trigger.click();
  const dialog = page.getByRole("dialog");
  await expect(dialog).toBeVisible();
  await dialog.getByText("配置类型与接入标识").click();
  await dialog.getByLabel("配置类型", { exact: true }).selectOption("model");
  await expect(dialog).toHaveAccessibleName("创建 模型服务");
  await page.keyboard.press("Escape");
  await expect(trigger).toBeFocused();
  const query = page.getByLabel("搜索配置");
  await query.fill("after-sales");
  const row = page
    .locator(".resource-row")
    .filter({ hasText: "after-sales" })
    .first();
  await row.click();
  await expect(page.locator(".resource-list")).not.toBeVisible();
  await page.locator(".back-to-list").click();
  await expect(query).toHaveValue("after-sales");
  await expect(row).toBeFocused();
});

test("手机工作台的抽屉不占用对话空间，返回后保留草稿", async ({ page }) => {
  await page.setViewportSize({ width: 390, height: 844 });
  await page.goto("/console/playground");
  const draft = page.getByLabel("消息内容");
  await draft.fill("未发送的草稿");
  for (const name of ["历史会话", "参与者与补充内容", "运行详情"]) {
    if (name !== "历史会话") await page.getByLabel("更多操作").click();
    const trigger = page.getByRole("button", { name, exact: true });
    await trigger.click();
    await expect(page.getByRole("dialog", { name, exact: true })).toBeVisible();
    expect(
      await page.evaluate(
        () => document.documentElement.scrollWidth <= innerWidth,
      ),
    ).toBeTruthy();
    await page.keyboard.press("Escape");
    await expect(trigger).toBeFocused();
    if (name !== "历史会话") await page.keyboard.press("Escape");
    await expect(draft).toHaveValue("未发送的草稿");
  }
});
