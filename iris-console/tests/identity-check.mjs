import { chromium, expect } from "@playwright/test";

const base = process.argv[2];
if (!/^http:\/\/127\.0\.0\.1:\d+$/.test(base))
  throw Error("Expected test server");
const browser = await chromium.launch();
try {
  const page = await browser.newPage();
  page.setDefaultTimeout(10000);
  const errors = [];
  page.on("pageerror", (error) => errors.push(error.message));
  async function signIn(name, tenant = "beta") {
    await page.goto(base + "/console/");
    await page.getByLabel("租户标识").fill(tenant);
    await page.locator("input[autocomplete=username]").fill(name);
    await page
      .locator("input[type=password]")
      .fill(process.env.IRIS_TEST_LOGIN);
    await page.getByText("进入工作台").click();
  }
  const nav = page.getByRole("navigation", { name: "主导航" });
  await signIn("admin", "default");
  await expect(page.locator(".workspace small")).toHaveText("default");
  await expect(page.locator(".sidebar-bottom small")).toContainText("default");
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
  await nav.getByText("系统管理", { exact: true }).click();
  await nav.getByRole("link", { name: "成员与权限", exact: true }).click();
  await page.getByRole("button", { name: "新建租户" }).click();
  await expect(page.getByLabel("环境", { exact: true })).toHaveValue("default");
  await page.keyboard.press("Escape");
  const beta = page.locator(".iam-row").filter({ hasText: "beta" });
  await beta.getByRole("button", { name: "编辑" }).click();
  await page.getByLabel("每月 Token 上限").fill("10000");
  await page.getByLabel("每百万 Token 单价").fill("2.5");
  await page.getByLabel("每月费用上限").fill("5");
  await page.getByLabel("文件存储上限").fill("1048576");
  await page.getByRole("button", { name: "保存", exact: true }).click();
  await expect(beta).toContainText("10,000");
  await expect(beta).toContainText("1 MiB");
  await page.getByLabel("退出登录").click();
  await expect(page.locator("input[type=password]")).toBeVisible();
  await signIn("lead");
  await nav.getByText("系统管理", { exact: true }).click();
  await nav.getByRole("link", { name: "成员与权限", exact: true }).click();
  await expect(page.getByText("alice", { exact: true }).first()).toBeVisible();
  await page.getByRole("button", { name: "本租户用量" }).click();
  await expect(page.getByLabel("配额使用情况")).toContainText("¥2.5");
  await expect(page.getByRole("button", { name: "编辑" })).toHaveCount(0);
  await page.getByRole("button", { name: "角色与权限", exact: true }).click();
  await page.getByRole("button", { name: "新建角色", exact: true }).click();
  await page.getByLabel("唯一标识").fill("ui-role");
  await page.getByLabel("名称", { exact: true }).fill("UI test role");
  await page.getByPlaceholder(/agent.execute/).fill("agent.execute:mock-agent");
  await page.getByRole("button", { name: "保存", exact: true }).click();
  await expect(page.getByText("ui-role", { exact: true })).toBeVisible();
  console.log("UI role ui-role");
  await page.getByLabel("退出登录").click();
  await expect(page.locator("input[type=password]")).toBeVisible();
  await signIn("alice");
  await expect(page.getByText("暂无可用的管理功能")).toBeVisible();
  await page.goto(base + "/console/chat?session=private");
  await expect(page).toHaveURL(base + "/console/");
  await expect(page.getByText("暂无可用的管理功能")).toBeVisible();
  await expect(nav).toHaveCount(0);
  await expect(page.locator(".composer")).toHaveCount(0);
  await page.getByRole("button", { name: "退出登录" }).click();
  await expect(page.locator("input[type=password]")).toBeVisible();
  expect(errors).toEqual([]);
} finally {
  await browser.close();
}
