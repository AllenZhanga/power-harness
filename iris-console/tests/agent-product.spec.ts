import { test, expect } from "@playwright/test";
import { randomUUID } from "node:crypto";

test("业务用户只填名称、目标与表达即可检查发布，工作台带入刚发布的 Agent", async ({
  page,
  request,
}) => {
  await page.setViewportSize({ width: 1024, height: 600 });
  await page.goto("/console/configs");
  await expect(
    page.getByRole("heading", { name: "Agent", exact: true }),
  ).toBeVisible();
  await expect(page.getByLabel("对话模型", { exact: true })).not.toBeVisible();
  expect(
    await page
      .locator(".resource-list")
      .evaluate((el) => el.scrollWidth <= el.clientWidth),
  ).toBeTruthy();
  await page.getByTestId("create-config").click();
  await page.getByLabel("显示名称", { exact: true }).fill("业务配置验收");
  const creating = page.waitForResponse(
    (r) =>
      r.url().endsWith("/admin/v1/configs") && r.request().method() === "POST",
  );
  await page.getByTestId("confirm-create-config").click();
  const created = await (await creating).json();
  const id = created.id;
  expect(created.config_key).toMatch(/^config-/);
  try {
    await expect(
      page.getByRole("heading", { name: "人设", exact: true }),
    ).toBeVisible();
    await expect(page).toHaveURL(new RegExp("id=" + id));
    await expect(
      page.getByLabel("角色与身份", { exact: true }),
    ).toBeInViewport();
    const publish = page.getByRole("button", {
      name: "检查并发布",
      exact: true,
    });
    await expect(publish).toBeInViewport();
    await page.getByLabel("提示词", { exact: true }).fill("先保存的工作目标");
    await page
      .getByLabel("发言风格", { exact: true })
      .fill("直接回答当前问题，不要求收齐无关信息。");
    await page.getByRole("button", { name: /^对话模型 ·/ }).click();
    await page.getByLabel("对话模型", { exact: true }).selectOption("mock");
    await page.getByRole("tab", { name: "基础", exact: true }).click();
    await page.getByText("插入运行变量", { exact: true }).click();
    const vars = page.getByLabel("固定变量 JSON", { exact: true });
    const save = page.getByRole("button", { name: "保存草稿", exact: true });
    await vars.fill('{"store":');
    await expect(save).toBeDisabled();
    await expect(publish).toBeDisabled();
    await expect(vars).toHaveValue('{"store":');
    await vars.fill('{"store":"一店"}');
    await save.click();
    await expect(page.getByRole("status")).toContainText("草稿已保存");
    await page
      .getByLabel("提示词", { exact: true })
      .fill("发布前最新的工作目标");
    await vars.fill('{"store":"二店"}');
    await publish.click();
    await expect(page.getByRole("status")).toContainText("版本已发布");
    const cfg = await (await request.get("/admin/v1/configs/" + id)).json();
    const doc = cfg.versions.find(
      (v: any) => v.id === cfg.published_version_id,
    ).document;
    expect(doc.instructions).toBe("发布前最新的工作目标");
    expect(doc.variables).toEqual({ store: "二店" });
    await page.getByRole("link", { name: "去工作台验证", exact: true }).click();
    await expect(page.getByLabel("对话 Agent", { exact: true })).toHaveValue(
      cfg.config_key,
    );
    await page
      .getByLabel("消息内容", { exact: true })
      .fill("验证发布后体验入口");
    const submitted = page.waitForResponse(
      (r) =>
        r.url().endsWith("/admin/v1/playground/runs") &&
        r.request().method() === "POST",
    );
    await page.getByRole("button", { name: "发送", exact: true }).click();
    const run = await (await submitted).json();
    await expect(page.locator(".message.assistant")).toContainText(
      "Mock 已收到",
    );
    await expect
      .poll(async () => {
        const value = await (
          await request.get(
            "/admin/v1/sessions/" + run.session_id + "/messages",
          )
        ).json();
        return value.items.filter((m: any) => m.actor === "assistant").length;
      })
      .toBe(1);
  } finally {
    const session = await (await request.get("/admin/v1/auth/session")).json();
    const cfg = await (await request.get("/admin/v1/configs/" + id)).json();
    await request.patch("/admin/v1/configs/" + id, {
      data: { status: "inactive", expected_version: cfg.version },
      headers: {
        "X-CSRF-Token": session.csrf_token,
        "Idempotency-Key": randomUUID(),
      },
    });
  }
});

test("人设、提示词变量、可选工具与接口示例来自实际草稿", async ({
  page,
  request,
}) => {
  const auth = await (await request.get("/admin/v1/auth/session")).json();
  const ids: string[] = [];
  async function post(path: string, data: any, method = "POST") {
    const r = await request.fetch("/admin/v1" + path, {
      method,
      data,
      headers: {
        "X-CSRF-Token": auth.csrf_token,
        "Idempotency-Key": randomUUID(),
      },
    });
    expect(r.ok(), await r.text()).toBeTruthy();
    return r.json();
  }
  async function config(kind: string, document: any) {
    const c = await post("/configs", {
      kind,
      config_key: "ui-direct-" + randomUUID(),
      name: "UI direct " + kind,
    });
    ids.push(c.id);
    const v = await post("/configs/" + c.id + "/versions", {
      version_key: "1",
      document,
    });
    const val = await post(
      "/configs/" + c.id + "/versions/" + v.id + "/validate",
      {},
    );
    expect(val.valid).toBeTruthy();
    await post("/configs/" + c.id + "/versions/" + v.id + "/publish", {
      expected_version: v.version,
      validated_digest: val.digest,
    });
    return c;
  }
  try {
    const skill = await config("skill", {
      name: "direct-method",
      description: "SKILL_INDEX",
      instructions: "SKILL_BODY_LAZY",
      resources: {},
    });
    const agent = await config("agent", {
      model: "mock",
      persona: "PERSONA_MARKER",
      reply_instructions: "STYLE_MARKER",
      instructions: "GOAL {{variables.office}} {{memory}}",
      variables: { office: "上海" },
      skills: [skill.config_key],
      builtin_tools: ["write_memory"],
      budget: { max_model_calls: 9 },
    });
    await page.goto("/console/configs?id=" + agent.id);
    await page
      .getByRole("button", { name: "实际生效内容", exact: true })
      .click();
    await expect(page.locator(".prompt-source-list")).toContainText(
      "PERSONA_MARKER",
    );
    await expect(page.locator(".prompt-source-list")).toContainText(
      "STYLE_MARKER",
    );
    await expect(page.locator(".prompt-source-list")).toContainText("上海");
    await page
      .getByRole("button", { name: "工具与 Skill", exact: true })
      .click();
    await expect(page.locator(".prompt-source-list")).toContainText(
      "write_memory",
    );
    await expect(page.locator(".prompt-source-list")).toContainText(
      "SKILL_INDEX",
    );
    await expect(page.locator(".prompt-source-list")).not.toContainText(
      "SKILL_BODY_LAZY",
    );
    await page.getByRole("button", { name: "对接接口", exact: true }).click();
    await expect(page.getByTestId("api-first-request")).toContainText(
      agent.config_key,
    );
    await expect(page.getByTestId("api-completed-response")).toContainText(
      "reply",
    );
    await page.getByRole("button", { name: "编辑内容", exact: true }).click();
    await page
      .getByLabel("提示词", { exact: true })
      .fill("GOAL_CHANGED {{memory}}");
    await page.getByRole("button", { name: "保存草稿", exact: true }).click();
    const cfg = await (
      await request.get("/admin/v1/configs/" + agent.id)
    ).json();
    const doc = cfg.versions.find((v: any) => v.status === "draft").document;
    expect(doc.variables).toEqual({ office: "上海" });
    expect(doc.builtin_tools).toEqual(["write_memory"]);
    expect(doc.budget.max_model_calls).toBe(9);
    expect(doc.scenario).toBeUndefined();
    expect(doc.runtime_prompt).toBeUndefined();
  } finally {
    for (const id of ids.reverse()) {
      const c = await (await request.get("/admin/v1/configs/" + id)).json();
      await post(
        "/configs/" + id,
        { expected_version: c.version, status: "inactive" },
        "PATCH",
      );
    }
  }
});
