import { expect, test } from "@playwright/test";

const active = {
  id: "a",
  config_key: "support",
  kind: "agent",
  status: "active",
  published_version_id: "v1",
  name: "业务助手",
};

test("空空间没有预填 Agent 或隐含授权", async ({ page }) => {
  await page.route("**/admin/v1/configs*", (route) =>
    route.fulfill({ json: { items: [] } }),
  );
  await page.goto("/console/apps?create=1");
  const select = page.getByLabel("默认 Agent", { exact: true });
  await expect(select).toHaveValue("");
  await expect(select).toBeDisabled();
  await expect(select.locator("option")).toHaveText(["未指定"]);
  await expect(page.locator("form input[type=checkbox]:checked")).toHaveCount(
    2,
  );
  await expect(page.getByLabel("查看运行")).toBeChecked();
  await expect(page.getByLabel("发起与取消运行")).toBeChecked();
  await page.getByText("完整授权 JSON").click();
  await expect(page.getByLabel("允许的 Agent")).toHaveValue("[]");
  await page.goto("/console/tests?create=1");
  const target = page.getByLabel("测试 Agent", { exact: true });
  await expect(target).toHaveValue("");
  await expect(target.locator("option")).toHaveText(["暂无已发布的 Agent"]);
});

test("默认 Agent 跟随当前授权，撤销授权清空默认值", async ({ page }) => {
  await page.route("**/admin/v1/configs*", (route) =>
    route.fulfill({
      json: {
        items: [
          active,
          {
            ...active,
            id: "b",
            config_key: "draft",
            name: "草稿助手",
            published_version_id: null,
          },
          {
            ...active,
            id: "c",
            config_key: "old",
            name: "停用助手",
            status: "inactive",
          },
        ],
      },
    }),
  );
  await page.goto("/console/apps?create=1");
  const select = page.getByLabel("默认 Agent", { exact: true });
  const grant = page.getByLabel("业务助手", { exact: true });
  await expect(grant).not.toBeChecked();
  await expect(page.getByText(/草稿助手|停用助手/)).toHaveCount(0);
  await grant.check();
  await expect(select.locator("option")).toHaveText(["未指定", "业务助手"]);
  await select.selectOption("support");
  await grant.uncheck();
  await expect(select).toHaveValue("");
  const all = page.getByLabel("全部 Agent", { exact: true });
  await all.check();
  await select.selectOption("support");
  await all.uncheck();
  await expect(select).toHaveValue("");
  await grant.check();
  await select.selectOption("support");
  await page.getByText("完整授权 JSON").click();
  await page.getByLabel("允许的 Agent").fill("[]");
  await page.getByLabel("应用名称").fill("界面校验");
  await page.getByLabel("应用标识").fill("ui-validation");
  let submitted = false;
  await page.route("**/admin/v1/apps", (route) => {
    submitted = true;
    return route.abort();
  });
  await page.getByRole("button", { name: "创建应用" }).click();
  await expect(page.getByText("默认 Agent 必须在可调用范围内")).toBeVisible();
  expect(submitted).toBe(false);
});

test("查看已有应用保持原授权和版本，不静默扩权", async ({ page }) => {
  await page.route("**/admin/v1/configs*", (route) =>
    route.fulfill({ json: { items: [active] } }),
  );
  await page.route("**/admin/v1/apps", (route) =>
    route.fulfill({
      json: {
        items: [
          {
            id: "existing",
            name: "已有应用",
            app_key: "existing",
            status: "active",
            default_agent: "support",
            allowed_agents: ["support", "support@1"],
            scopes: ["runs:read", "knowledge:read"],
            quota: {},
          },
        ],
      },
    }),
  );
  await page.route("**/admin/v1/apps/existing/api-keys", (route) =>
    route.fulfill({ json: { items: [] } }),
  );
  await page.goto("/console/apps?id=existing");
  await expect(page.getByLabel("默认 Agent", { exact: true })).toHaveValue(
    "support",
  );
  await expect(page.getByLabel("检索知识库")).toBeChecked();
  await expect(page.getByLabel("发起与取消运行")).not.toBeChecked();
  await page.getByText("完整授权 JSON").click();
  expect(
    JSON.parse(await page.getByLabel("允许的 Agent").inputValue()),
  ).toEqual(["support", "support@1"]);
});
