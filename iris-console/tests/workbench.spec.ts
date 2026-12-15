import { expect, test } from "@playwright/test";

test("六项菜单在配置切换及旧链接下只选中一个入口", async ({ page }) => {
  await page.goto("/console/chat?session=private");
  await expect(page).toHaveURL(/\/console\/$/);
  const nav = page.getByRole("navigation", { name: "主导航" });
  const selected = nav.locator(".selected");
  await expect(
    nav.locator(":scope > a, :scope > details > summary"),
  ).toHaveText([
    "工作台",
    "Agent",
    "知识库",
    "工具与技能",
    "运行记录",
    "系统管理",
  ]);
  await expect(selected).toHaveText("工作台");
  await nav.getByText("工具与技能").click();
  await page.getByRole("button", { name: "Skill", exact: true }).click();
  await expect(page).toHaveURL(/kind=skill/);
  await page.reload();
  await expect(selected).toHaveText("工具与技能");
  await nav.getByText("Agent", { exact: true }).click();
  await page.getByRole("link", { name: "测试用例" }).click();
  await expect(selected).toHaveText("Agent");
  await expect(page).toHaveURL(/\/tests$/);
  await nav.getByText("系统管理").click();
  await nav.getByText("模型服务").click();
  await expect(selected).toHaveText("模型服务");
  await expect(nav.locator('a[aria-current="page"]')).toHaveCount(1);
  await page.goBack();
  await expect(selected).toHaveText("Agent");
});

test("旧体验台链接保留 Agent 和会话，查看概况再返回不重复执行", async ({
  page,
}) => {
  const submissions: string[] = [];
  page.on("request", (r) => {
    if (r.url().endsWith("/playground/runs") && r.method() === "POST")
      submissions.push(r.url());
  });
  await page.goto("/console/playground?agent=mock-agent");
  await expect(page).toHaveURL(/\/console\/\?agent=mock-agent$/);
  const agent = page.getByLabel("对话 Agent");
  await expect(agent).toHaveValue("mock-agent");
  await page.getByLabel("消息内容").fill("工作台会话验收");
  const submitted = page.waitForResponse((r) =>
    r.url().endsWith("/playground/runs"),
  );
  await page.getByRole("button", { name: "发送", exact: true }).click();
  const run = await (await submitted).json();
  console.log("工作台", run.session_id, run.run_id);
  const reply = page.locator(".message.assistant");
  await expect(reply).toContainText("Mock 已收到");
  await page.goto("/console/playground?agent=other&session=" + run.session_id);
  await expect(reply).toContainText("Mock 已收到");
  await expect(agent).toHaveValue("mock-agent");
  await page.locator(".summary-strip").click();
  const drawer = page.getByRole("dialog", { name: "运行概况" });
  await expect(drawer.getByText("需要处理")).toBeVisible();
  await drawer.getByText("全部记录").click();
  await expect(page).toHaveURL(/\/runs$/);
  await page.getByRole("link", { name: "工作台", exact: true }).click();
  await expect(reply).toContainText("Mock 已收到");
  await page.reload();
  await expect(reply).toContainText("Mock 已收到");
  expect(submissions).toHaveLength(1);
  // Keep the shared Playwright login valid for the remaining tests.
  await page.route("**/auth/logout", (route) => route.fulfill({ json: {} }));
  await page.getByLabel("退出登录").click();
  await expect(page.locator('input[type="password"]')).toBeVisible();
  await expect(page).toHaveURL(/\/console\/$/);
});

test("手机导航与概况抽屉保留草稿，发送区位于首屏", async ({ page }) => {
  await page.goto("/console/");
  for (const [width, height] of [
    [1366, 768],
    [1024, 600],
    [390, 844],
    [360, 640],
  ]) {
    await page.setViewportSize({ width, height });
    await expect(
      page.getByRole("button", { name: "发送", exact: true }),
    ).toBeInViewport({ ratio: 1 });
    expect(
      await page.evaluate(() => document.documentElement.scrollWidth),
    ).toBeLessThanOrEqual(width);
  }
  const input = page.getByLabel("消息内容");
  await input.fill("保留这段草稿");
  await page.getByLabel("更多操作").click();
  await page.locator(".summary-strip").click();
  await expect(page.getByRole("dialog", { name: "运行概况" })).toBeVisible();
  await page.keyboard.press("Escape");
  await page.keyboard.press("Escape");
  await expect(input).toHaveValue("保留这段草稿");
  await page.getByLabel("打开导航").click();
  const nav = page.getByRole("navigation", { name: "主导航" });
  await expect(nav.locator(".selected")).toHaveText("工作台");
  await nav.getByText("知识库").click();
  await expect(nav).not.toBeVisible();
  await expect(page).toHaveURL(/\/knowledge$/);
});
