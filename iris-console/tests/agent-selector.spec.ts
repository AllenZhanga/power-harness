import { test, expect } from "@playwright/test";
import { randomUUID } from "node:crypto";
import { resolve } from "node:path";

test("Agent 选择框仅列出启用且已发布的配置，并跟随启停状态", async ({
  page,
  request,
}) => {
  const session = await (await request.get("/admin/v1/auth/session")).json();
  async function mutate(path: string, data: unknown, method = "POST") {
    const response = await request.fetch("/admin/v1" + path, {
      method,
      data,
      headers: {
        "X-CSRF-Token": session.csrf_token,
        "Idempotency-Key": randomUUID(),
      },
    });
    expect(response.status(), path).toBe(200);
    return response.json();
  }
  const configs: any[] = [];
  async function create(label: string) {
    const cfg = await mutate("/configs", {
      kind: "agent",
      config_key: "ui-selector-" + randomUUID(),
      name: label,
    });
    configs.push(cfg);
    return cfg;
  }
  async function status(cfg: any, value: string) {
    const current = await (
      await request.get("/admin/v1/configs/" + cfg.id)
    ).json();
    return mutate(
      "/configs/" + cfg.id,
      { expected_version: current.version, status: value },
      "PATCH",
    );
  }
  try {
    const published = await create("选择列表回归：已发布 Agent");
    const draft = await create("选择列表回归：未发布 Agent");
    const version = await mutate(`/configs/${published.id}/versions`, {
      version_key: "1.0.0",
      document: { instructions: "选择列表回归测试。", model: "mock" },
    });
    const validation = await mutate(
      `/configs/${published.id}/versions/${version.id}/validate`,
      {},
    );
    expect(validation.valid).toBe(true);
    await mutate(`/configs/${published.id}/versions/${version.id}/publish`, {
      expected_version: version.version,
      validated_digest: validation.digest,
    });
    await status(published, "inactive");
    await page.goto("/console/playground");
    const select = page.getByLabel("对话 Agent", { exact: true });
    await expect(select.locator('option[value="after-sales"]')).toHaveCount(1);
    await expect(
      select.locator(`option[value="${published.config_key}"]`),
    ).toHaveCount(0);
    await expect(
      select.locator(`option[value="${draft.config_key}"]`),
    ).toHaveCount(0);
    const items = (
      await (await request.get("/admin/v1/configs?kind=agent")).json()
    ).items;
    await expect(select.locator("option")).toHaveCount(
      items.filter((a: any) => a.status === "active" && a.published_version_id)
        .length,
    );

    await status(published, "active");
    await page.reload();
    await expect(
      select.locator(`option[value="${published.config_key}"]`),
    ).toHaveCount(1);
    await status(published, "inactive");
    await page.reload();
    await expect(select.locator('option[value="after-sales"]')).toHaveCount(1);
    await expect(
      select.locator(`option[value="${published.config_key}"]`),
    ).toHaveCount(0);
    await page.screenshot({
      path: resolve(
        import.meta.dirname,
        "../../.run/screenshots/agent-selector-fixed.png",
      ),
      fullPage: true,
    });
    await test.info().attach("Agent 选择列表", {
      body: JSON.stringify(await select.locator("option").allTextContents()),
      contentType: "application/json",
    });
  } finally {
    for (const cfg of configs) await status(cfg, "inactive");
  }
});
