import { test, expect } from "@playwright/test";
import { randomUUID } from "node:crypto";

test("提示词与可选安全护栏在 Agent 内编辑并发布", async ({ page, request }) => {
  let id = "";
  const auth = await (await request.get("/admin/v1/auth/session")).json();
  try {
    await page.goto("/console/configs");
    await page.getByTestId("create-config").click();
    await page
      .getByLabel("显示名称", { exact: true })
      .fill("UI 直接提示与护栏");
    const creating = page.waitForResponse(
      (r) =>
        r.url().endsWith("/admin/v1/configs") &&
        r.request().method() === "POST",
    );
    await page.getByTestId("confirm-create-config").click();
    id = (await (await creating).json()).id;
    await expect(page).toHaveURL(new RegExp("id=" + id));
    await page
      .getByLabel("角色与身份", { exact: true })
      .fill("我是一个可配置助手");
    await page.getByLabel("发言风格", { exact: true }).fill("自然、简洁");
    await page
      .getByLabel("提示词", { exact: true })
      .fill("BROWSER_MANAGED_PROMPT {{participants}}");
    await page.getByRole("tab", { name: "输出与安全", exact: true }).click();
    await expect(page.getByText("交付核验", { exact: true })).toHaveCount(0);
    await page.getByLabel("启用回复安全护栏", { exact: true }).check();
    await page.getByLabel("核验事实来源和操作回执").check();
    const correction = page.getByLabel("拦截后允许模型纠正一次");
    await expect(correction).not.toBeChecked();
    await correction.check();
    await page
      .getByLabel("护栏审查提示词", { exact: true })
      .fill(
        "MANAGED_GUARD_POLICY：审查候选，使用 review_reply 返回 allow 或 block。",
      );
    await page.getByRole("button", { name: "检查并发布", exact: true }).click();
    await expect(page.getByRole("status")).toContainText("版本已发布");
    const cfg = await (await request.get("/admin/v1/configs/" + id)).json();
    const doc = cfg.versions.find(
      (v: any) => v.id === cfg.published_version_id,
    ).document;
    expect(doc.guardrail.enabled).toBe(true);
    expect(doc.guardrail.require_evidence).toBe(true);
    expect(doc.guardrail.allow_correction).toBe(true);
    expect(doc.guardrail).not.toHaveProperty("mode");
    expect(doc.builtin_tools ?? []).toEqual([]);
    expect(doc.guardrail.instructions).toContain("MANAGED_GUARD_POLICY");
    expect(doc.persona).toBe("我是一个可配置助手");
    await page
      .getByRole("button", { name: "实际生效内容", exact: true })
      .click();
    await expect(
      page.getByText("安全护栏的实际提示与请求", { exact: true }),
    ).toBeVisible();
    await page
      .getByText("查看护栏提示、模型参数和 Schema", { exact: true })
      .click();
    await expect(
      page.locator("pre").filter({ hasText: "MANAGED_GUARD_POLICY" }),
    ).toBeVisible();
    await page.screenshot({
      path: "../.run/screenshots/managed-agent-guardrail.png",
      fullPage: true,
    });
  } finally {
    if (id) {
      const c = await (await request.get("/admin/v1/configs/" + id)).json();
      await request.patch("/admin/v1/configs/" + id, {
        data: { status: "inactive", expected_version: c.version },
        headers: {
          "X-CSRF-Token": auth.csrf_token,
          "Idempotency-Key": randomUUID(),
        },
      });
    }
  }
});

test("模型思考模式可通过管理页面配置并发布", async ({ page, request }) => {
  const session = await (await request.get("/admin/v1/auth/session")).json();
  const key = "ui-thinking-" + randomUUID();
  let id = "";
  try {
    await page.goto("/console/configs");
    await page.getByTestId("create-config").click();
    if (!(await page.getByLabel("配置类型", { exact: true }).isVisible()))
      await page.getByText("配置类型与接入标识", { exact: true }).click();
    await page.getByLabel("配置类型", { exact: true }).selectOption("model");
    await page.getByLabel("配置标识", { exact: true }).fill(key);
    await page.getByLabel("显示名称", { exact: true }).fill("UI 模型思考模式");
    await page.getByTestId("confirm-create-config").click();
    await expect(
      page.getByLabel("模型思考模式", { exact: true }),
    ).toBeVisible();
    id = new URL(page.url()).searchParams.get("id")!;
    await page
      .getByLabel("模型思考模式", { exact: true })
      .selectOption("enabled");
    await page.getByLabel("新版本号", { exact: true }).fill("1");
    await page.getByRole("button", { name: "保存草稿", exact: true }).click();
    await page.getByRole("button", { name: "校验配置", exact: true }).click();
    await expect(page.getByText("✓ 校验通过", { exact: true })).toBeVisible();
    await page.getByRole("button", { name: "发布版本", exact: true }).click();
    await expect(page.getByRole("status")).toContainText("版本已发布");
    const config = await (await request.get("/admin/v1/configs/" + id)).json();
    expect(
      config.versions.find((v: any) => v.id === config.published_version_id)
        .document.thinking,
    ).toBe("enabled");
  } finally {
    if (id) {
      const c = await (await request.get("/admin/v1/configs/" + id)).json();
      const response = await request.patch("/admin/v1/configs/" + id, {
        data: { expected_version: c.version, status: "inactive" },
        headers: {
          "X-CSRF-Token": session.csrf_token,
          "Idempotency-Key": randomUUID(),
        },
      });
      expect(response.ok()).toBeTruthy();
    }
  }
});
