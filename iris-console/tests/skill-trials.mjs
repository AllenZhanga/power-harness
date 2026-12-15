import { chromium, expect } from "@playwright/test";
const input = JSON.parse(process.env.IRIS_TRIAL_FIXTURE);
const b = await chromium.launch();
const p = await b.newPage({ viewport: { width: 1440, height: 1000 } });
p.setDefaultTimeout(9000);
const errors = [];
p.on("pageerror", (err) => errors.push(err.message));
p.on("response", async (res) => {
  if (
    res.url().endsWith("/test-executions") &&
    res.request().method() === "POST"
  )
    console.log("execution", (await res.json()).id);
});
try {
  await p.goto(input.url + "/console/");
  await p.locator("input[type=password]").fill(input.password);
  await p.getByRole("button", { name: "进入工作台" }).click();
  await p.locator(".shell").waitFor();
  await p.goto(input.url + "/console/configs?kind=skill&id=" + input.id);
  const panel = p.locator(".skill-trials");
  await expect(panel).toContainText("3 个随包用例");
  await panel
    .getByRole("combobox")
    .nth(1)
    .selectOption({ label: "查询并解释进度" });
  await panel.getByRole("button", { name: "模拟试跑" }).click();
  await expect(panel).toContainText("断言通过", { timeout: 20000 });
  await panel.getByRole("link").click();
  const timeline = p.locator(".timeline");
  await expect(timeline).toContainText("读取资料");
  await expect(timeline).toContainText("更新记忆");
  await expect(timeline).toContainText("工具成功");
  await expect(timeline).toContainText("输入");
  const id = new URL(p.url()).searchParams.get("id");
  const row = await (
    await p.request.get(input.url + "/admin/v1/runs/" + id)
  ).json();
  console.log(
    "run",
    id,
    row.session_id,
    row.actions.map((a) => a.id),
  );
  await timeline.getByRole("button", { name: "Skill", exact: true }).click();
  await expect(timeline.locator("li")).toHaveCount(2);

  await timeline.getByRole("button", { name: "模型", exact: true }).click();
  await timeline.locator(".jump").first().click();
  await expect(p.getByText("实际输入", { exact: true }).first()).toBeVisible();
  await p.getByRole("button", { name: "执行过程", exact: true }).click();
  await p.setViewportSize({ width: 390, height: 844 });
  await expect(timeline).toBeVisible();
  console.log(
    "mobile bounds",
    await timeline.evaluate((e) => [e.clientWidth, e.scrollWidth]),
  );
  await expect(
    timeline.evaluate((e) => e.clientWidth >= e.scrollWidth - 1),
  ).resolves.toBeTruthy();
  await p.goto(input.url + "/console/playground?session=" + row.session_id);
  await p.getByRole("button", { name: "运行详情", exact: true }).click();
  await expect(timeline).toContainText("读取资料");
  await expect(timeline).toContainText("输入");
  console.log("ok desktop + mobile + playground");
  if (errors.length) throw Error(errors.join(","));
} finally {
  await b.close();
}
