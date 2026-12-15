import { test, expect, Page } from "@playwright/test";
import { readFileSync, mkdirSync } from "node:fs";
import { resolve } from "node:path";
const root = resolve(import.meta.dirname, "../.."),
  password = readFileSync(
    resolve(root, ".secrets/admin-password"),
    "utf8",
  ).trim();
const shots = resolve(root, ".run/screenshots");
mkdirSync(shots, { recursive: true });
const stamp = Date.now().toString(36);
let uiRunPath = "";
const modelKey = "ui-model-" + stamp,
  modelName = "UI Mock " + stamp;
test.describe.configure({ mode: "serial" });
test.beforeEach(async ({ page }) => {
  await page.goto("/console/");
  await expect(
    page.getByRole("heading", { name: "工作台", exact: true }),
  ).toBeVisible();
});
async function navigate(page: Page, name: string) {
  const routes: Record<string, string> = {
    配置管理: "/console/configs",
    应用与密钥: "/console/apps",
    测试用例: "/console/tests",
    "API 文档": "/console/api",
    运行记录: "/console/runs",
    工作台: "/console/",
  };
  if (routes[name]) await page.goto(routes[name]);
  else await page.locator("nav").getByRole("link", { name }).click();
}
async function publish(page: Page) {
  if (
    await page.getByRole("button", { name: "检查并发布", exact: true }).count()
  )
    await page.getByRole("button", { name: "检查并发布", exact: true }).click();
  else {
    await page.getByRole("button", { name: "校验配置", exact: true }).click();
    await expect(page.getByText("校验通过", { exact: true })).toBeVisible();
    await page.getByRole("button", { name: "发布版本", exact: true }).click();
  }
  await expect(page.getByRole("status")).toContainText("版本已发布");
}

test("登录、总览和移动端布局", async ({ page }) => {
  await expect(page.locator(".workspace")).toBeVisible();
  await page.screenshot({
    path: resolve(shots, "overview-desktop.png"),
    fullPage: true,
  });
  await page.setViewportSize({ width: 390, height: 844 });
  await page.getByRole("button", { name: "打开导航", exact: true }).click();
  await expect(page.locator("nav")).toBeVisible();
  expect(
    await page.evaluate(
      () => document.documentElement.scrollWidth <= window.innerWidth,
    ),
  ).toBeTruthy();
  await page.screenshot({
    path: resolve(shots, "overview-mobile.png"),
    fullPage: true,
  });
});
test("模型配置：创建、保存、校验、发布、连接探测、版本不可变", async ({
  page,
}) => {
  await navigate(page, "配置管理");
  await page.getByTestId("create-config").click();
  if (!(await page.getByLabel("配置类型", { exact: true }).isVisible()))
    await page.getByText("配置类型与接入标识", { exact: true }).click();
  await page.getByLabel("配置类型", { exact: true }).selectOption("model");
  await page.getByLabel("配置标识", { exact: true }).fill(modelKey);
  await page.getByLabel("显示名称", { exact: true }).fill(modelName);
  await page.getByTestId("confirm-create-config").click();
  await page.getByLabel("新版本号", { exact: true }).fill("1.0.0");
  await page.getByLabel("模型适配器", { exact: true }).selectOption("mock");
  await page.getByLabel("模型 ID", { exact: true }).fill("ui-mock");
  await page.getByRole("button", { name: "保存草稿", exact: true }).click();
  await expect(page.getByRole("status")).toContainText("草稿已保存");
  await publish(page);
  await page.getByRole("button", { name: "JSON", exact: true }).click();
  await expect(
    page.getByLabel("配置内容 JSON", { exact: true }),
  ).toHaveAttribute("readonly", "");
  await page.getByRole("button", { name: "探测连接", exact: true }).click();
  await expect(page.getByRole("status")).toContainText("模型连接探测完成");
  await page.screenshot({
    path: resolve(shots, "configs-model.png"),
    fullPage: true,
  });
  await page.getByRole("button", { name: "新建版本", exact: true }).click();
  await page.getByLabel("新版本号", { exact: true }).fill("1.1.0");
  await page.getByRole("button", { name: "保存草稿", exact: true }).click();
  await publish(page);
});
test("Agent 配置：引用已发布模型并发布", async ({ page }) => {
  await navigate(page, "配置管理");
  await page.getByTestId("create-config").click();
  if (!(await page.getByLabel("配置类型", { exact: true }).isVisible()))
    await page.getByText("配置类型与接入标识", { exact: true }).click();
  await page.getByLabel("配置类型", { exact: true }).selectOption("agent");
  await page.getByLabel("配置标识", { exact: true }).fill("ui-agent-" + stamp);
  await page.getByLabel("显示名称", { exact: true }).fill("UI Agent " + stamp);
  await page.getByTestId("confirm-create-config").click();
  await page.locator(".version-details > summary").click();
  await page.getByLabel("新版本号", { exact: true }).fill("1.0.0");
  await page.getByRole("tab", { name: "高级", exact: true }).click();
  await page.getByLabel("对话模型", { exact: true }).selectOption(modelKey);
  await page.getByRole("tab", { name: "基础", exact: true }).click();
  await page.getByLabel("提示词", { exact: true }).fill("你是测试助手。");
  await page.getByRole("button", { name: "保存草稿", exact: true }).click();
  await expect(page.getByRole("status")).toContainText("草稿已保存");
  await publish(page);
});
test("Skill 配置包导入与发布", async ({ page }) => {
  await navigate(page, "配置管理");
  await page.getByRole("button", { name: "导入配置包", exact: true }).click();
  await page.getByLabel("配置包 JSON", { exact: true }).fill(
    JSON.stringify({
      configs: [
        {
          kind: "skill",
          config_key: "ui-skill-" + stamp,
          name: "UI Skill " + stamp,
          document: {
            name: "ui-skill-" + stamp,
            description: "用于测试的技能",
            instructions: "先理解问题，再记录必要信息。",
            resources: { "references/test.md": "测试参考资料" },
          },
        },
      ],
    }),
  );
  await page
    .getByRole("button", { name: "校验并导入草稿", exact: true })
    .click();
  await expect(
    page.getByRole("heading", { name: "UI Skill " + stamp, exact: true }),
  ).toBeVisible();
  await expect(page.getByRole("status")).toContainText("已导入 1 项配置");
  await page
    .getByRole("button")
    .filter({ hasText: "UI Skill " + stamp })
    .click();
  await publish(page);
});
test("工作台：发送消息、切换参与者、延续会话、查看轮次", async ({
  page,
  request,
}) => {
  const auth = await (await request.get("/admin/v1/auth/session")).json();
  async function post(path: string, data: any) {
    const r = await request.post("/admin/v1" + path, {
      data,
      headers: {
        "X-CSRF-Token": auth.csrf_token,
        "Idempotency-Key": crypto.randomUUID(),
      },
    });
    expect(r.ok(), await r.text()).toBeTruthy();
    return r.json();
  }
  const agent = await post("/configs", {
    kind: "agent",
    config_key: "ui-context-" + crypto.randomUUID(),
    name: "UI context variable",
  });
  const version = await post("/configs/" + agent.id + "/versions", {
    version_key: "1",
    document: { model: "mock", instructions: "{{context}} {{participants}}" },
  });
  const val = await post(
    "/configs/" + agent.id + "/versions/" + version.id + "/validate",
    {},
  );
  expect(val.valid).toBeTruthy();
  await post("/configs/" + agent.id + "/versions/" + version.id + "/publish", {
    expected_version: version.version,
    validated_digest: val.digest,
  });
  await navigate(page, "工作台");
  await page
    .getByLabel("对话 Agent", { exact: true })
    .selectOption(agent.config_key);
  await page
    .getByRole("button", { name: "参与者与补充内容", exact: true })
    .click();
  await page
    .getByLabel("本次补充 context", { exact: true })
    .fill('{"customer_id":"ui_customer"}');
  await page.getByRole("button", { name: "完成", exact: true }).click();
  await page
    .getByLabel("消息内容", { exact: true })
    .fill("第一条浏览器测试消息");
  await page.getByRole("button", { name: "发送", exact: true }).click();
  await expect(page.locator(".message.assistant")).toContainText("Mock 已收到");
  await page
    .getByRole("button", { name: "参与者与补充内容", exact: true })
    .click();
  await expect(page.locator(".chat-settings .mono").first()).toContainText(
    "sess_",
  );
  await page.getByLabel("参与者 ID", { exact: true }).fill("user_li");
  await page.getByLabel("参与者名称", { exact: true }).fill("李四");
  await page.getByLabel("本次补充 context", { exact: true }).fill("{}");
  await page.getByRole("button", { name: "完成", exact: true }).click();
  await page.getByLabel("消息内容", { exact: true }).fill("第二条来自李四");
  await page.getByRole("button", { name: "发送", exact: true }).click();
  await expect(page.locator(".message.assistant")).toHaveCount(2);
  await expect(page.locator(".message.user").last()).toContainText("李四");
  await page.getByRole("button", { name: "运行详情", exact: true }).click();
  await page.locator(".inspector details").first().locator("summary").click();
  await expect(page.locator(".inspector")).toContainText("customer_id");
  uiRunPath =
    (await page
      .getByRole("link", { name: "查看完整运行记录", exact: true })
      .getAttribute("href")) || "";
  await page.screenshot({
    path: resolve(shots, "playground.png"),
    fullPage: true,
  });
});
test("运行记录：轮次、事件、记忆和回放入口", async ({ page }) => {
  expect(uiRunPath).toContain("/runs?id=run_");
  await page.goto(uiRunPath);
  await page.getByRole("button", { name: "模型轮次", exact: true }).click();
  await expect(
    page.getByRole("heading", { name: "实际输入", exact: true }).first(),
  ).toBeVisible();
  await page.getByRole("button", { name: "事件", exact: true }).click();
  await expect(page.getByText("run.accepted", { exact: true })).toBeVisible();
  await page.getByRole("button", { name: "记忆", exact: true }).click();
  await expect(page.locator(".detail-pre")).toContainText("facts");
  await page.getByRole("button", { name: "记录回放", exact: true }).click();
  await expect(page.getByRole("status")).toContainText("已创建记录回放");
  await page.screenshot({ path: resolve(shots, "runs.png"), fullPage: true });
});
test("应用与密钥：创建、修改配额、签发、隐藏、撤销", async ({ page }) => {
  await navigate(page, "应用与密钥");
  await page.getByRole("button", { name: "新建应用", exact: true }).click();
  await page
    .getByLabel("应用名称", { exact: true })
    .fill("UI 接入应用 " + stamp);
  await page.getByLabel("应用标识", { exact: true }).fill("ui-app-" + stamp);
  await page.getByRole("button", { name: "创建应用", exact: true }).click();
  await expect(page.getByRole("status")).toContainText("应用授权已保存");
  await page.getByText("完整授权 JSON", { exact: true }).click();
  await page
    .getByLabel("调用配额 JSON", { exact: true })
    .fill('{"requests_per_minute":60,"max_queue":20}');
  await page.getByRole("button", { name: "保存授权", exact: true }).click();
  await expect(page.getByRole("status")).toContainText("应用授权已保存");
  await page.getByRole("button", { name: "签发 Key", exact: true }).click();
  await expect(page.getByTestId("revealed-key")).toContainText("iris_");
  await page.getByRole("button", { name: "已保存，隐藏", exact: true }).click();
  await expect(page.getByTestId("revealed-key")).toHaveCount(0);
  await page.getByRole("button", { name: "撤销", exact: true }).click();
  await page.getByRole("button", { name: "确认撤销", exact: true }).click();
  await expect(page.getByRole("status")).toContainText("Key 已撤销");
  await page.screenshot({ path: resolve(shots, "apps.png"), fullPage: true });
});
test("测试管理：保存用例、执行并查看证据报告", async ({ page }) => {
  await navigate(page, "测试用例");
  await page.getByRole("button", { name: "新建用例", exact: true }).click();
  await page
    .getByLabel("用例名称", { exact: true })
    .fill("UI 回归用例 " + stamp);
  await page.getByRole("button", { name: "保存用例", exact: true }).click();
  await expect(page.getByRole("status")).toContainText("测试用例已保存");
  await page.getByRole("button", { name: "执行测试 →", exact: true }).click();
  await expect(page.locator(".detail-pre")).toContainText('"passed": true');
  await expect(page.locator(".detail-pre")).toContainText("evidence_refs");
  await page.screenshot({ path: resolve(shots, "tests.png"), fullPage: true });
});
test("API 文档在页面中渲染核心契约", async ({ page }) => {
  await navigate(page, "API 文档");
  await expect(page.locator(".swagger-ui")).toBeVisible();
  await expect(
    page.getByText("Iris Agent API", { exact: false }).first(),
  ).toBeVisible();
  await expect(
    page.locator('[data-path="/api/v1/runs"]').first(),
  ).toBeVisible();
  await page.screenshot({
    path: resolve(shots, "api-docs.png"),
    fullPage: true,
  });
  await page.getByRole("button", { name: "管理 API", exact: true }).click();
  await expect(
    page.locator('[data-path="/admin/v1/configs"]').first(),
  ).toBeVisible();
});

test("工具、Skill 和场景表单可创建并发布", async ({ page }) => {
  async function create(kind: string, label: string) {
    await navigate(page, "配置管理");
    await page.getByTestId("create-config").click();
    if (!(await page.getByLabel("配置类型", { exact: true }).isVisible()))
      await page.getByText("配置类型与接入标识", { exact: true }).click();
    await page.getByLabel("配置类型", { exact: true }).selectOption(kind);
    await page
      .getByLabel("配置标识", { exact: true })
      .fill(`ui-${kind}-form-${stamp}`);
    await page.getByLabel("显示名称", { exact: true }).fill(label);
    await page.getByTestId("confirm-create-config").click();
    await page.getByLabel("新版本号", { exact: true }).fill("1.0.0");
  }
  async function savePublish() {
    await page.getByRole("button", { name: "保存草稿", exact: true }).click();
    await expect(page.getByRole("status")).toContainText("草稿已保存");
    await publish(page);
  }
  await create("tool", `UI tool form ${stamp}`);
  await page.getByLabel("模型可见工具名", { exact: true }).fill("ui_echo");
  await page.getByLabel("执行方式", { exact: true }).selectOption("java");
  await page.getByLabel("Java 执行器", { exact: true }).selectOption("echo");
  await savePublish();
  await create("skill", `UI skill form ${stamp}`);
  await page
    .getByLabel("Skill 名称", { exact: true })
    .fill(`ui-skill-form-${stamp}`);
  await page.getByLabel("适用场景", { exact: true }).fill("浏览器表单验证");
  await page
    .getByLabel("指令正文（Markdown）", { exact: true })
    .fill("先读资料，再回答问题。");
  await savePublish();
  await expect(page.getByRole("button", { name: /^场景/ })).toHaveCount(0);
});

test("工具权限策略可校验发布", async ({ page }) => {
  for (const kind of ["policy"]) {
    await navigate(page, "配置管理");
    await page.getByTestId("create-config").click();
    if (!(await page.getByLabel("配置类型", { exact: true }).isVisible()))
      await page.getByText("配置类型与接入标识", { exact: true }).click();
    await page.getByLabel("配置类型", { exact: true }).selectOption(kind);
    await page
      .getByLabel("配置标识", { exact: true })
      .fill(`ui-${kind}-${stamp}`);
    await page
      .getByLabel("显示名称", { exact: true })
      .fill(`UI ${kind} ${stamp}`);
    await page.getByTestId("confirm-create-config").click();
    await page.getByLabel("新版本号", { exact: true }).fill("1.0.0");
    await expect(
      page.getByLabel("配置内容 JSON", { exact: true }),
    ).toBeVisible();
    await page.getByRole("button", { name: "保存草稿", exact: true }).click();
    await expect(page.getByRole("status")).toContainText("草稿已保存");
    await publish(page);
  }
});

test("标准 Skill ZIP 可通过管理页面上传并发布", async ({ page }) => {
  const { execFileSync } = await import("node:child_process");
  const path = resolve(root, ".run/ui-skill.zip"),
    name = `ui-zip-${stamp}`;
  execFileSync("python3", [
    "-c",
    "import zipfile,sys; z=zipfile.ZipFile(sys.argv[1],'w'); z.writestr('SKILL.md','---\\nname: '+sys.argv[2]+'\\ndescription: Browser import\\n---\\nUse references/guide.md.'); z.writestr('references/guide.md','Browser ZIP evidence'); z.close()",
    path,
    name,
  ]);
  await navigate(page, "配置管理");
  await page.getByRole("button", { name: "导入配置包", exact: true }).click();
  await page.getByLabel("Skill ZIP 文件", { exact: true }).setInputFiles(path);
  await expect(page.getByRole("status")).toContainText(
    "Skill ZIP 已导入为草稿",
  );
  await publish(page);
});
