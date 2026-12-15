import { test, expect, APIRequestContext } from "@playwright/test";
import { randomUUID } from "node:crypto";

async function admin(
  request: APIRequestContext,
  path: string,
  data: any,
  method = "POST",
) {
  const session = await (await request.get("/admin/v1/auth/session")).json();
  const response = await request.fetch("/admin/v1" + path, {
    method,
    data,
    headers: {
      "X-CSRF-Token": session.csrf_token,
      "Idempotency-Key": randomUUID(),
    },
  });
  expect(response.ok(), await response.text()).toBeTruthy();
  return response.json();
}

test("私有模型可通过表单发布、探测并用于真实协议对话", async ({
  page,
  request,
}) => {
  const ids: string[] = [];
  try {
    await page.goto("/console/configs");
    await page.getByTestId("create-config").click();
    if (!(await page.getByLabel("配置类型", { exact: true }).isVisible()))
      await page.getByText("配置类型与接入标识", { exact: true }).click();
    await page.getByLabel("配置类型", { exact: true }).selectOption("model");
    const key = "ui-private-" + randomUUID();
    await page.getByLabel("配置标识", { exact: true }).fill(key);
    await page.getByLabel("显示名称", { exact: true }).fill("私有模型协议验收");
    const creating = page.waitForResponse(
      (r) =>
        r.url().endsWith("/admin/v1/configs") &&
        r.request().method() === "POST",
    );
    await page.getByTestId("confirm-create-config").click();
    const config = await (await creating).json();
    ids.push(config.id);
    await expect(page).toHaveURL(new RegExp("id=" + config.id));
    await page.getByLabel("新版本号", { exact: true }).fill("1");
    await page
      .getByLabel("模型适配器", { exact: true })
      .selectOption("openai-compatible");
    await page.getByText("高级设置 · 使用部署端密钥引用").click();
    await expect(
      page.getByLabel("服务端密钥引用", { exact: true }),
    ).toHaveValue("");
    await page.getByLabel("模型 ID", { exact: true }).fill("fixture-default");
    await page
      .getByLabel("API 地址", { exact: true })
      .fill("https://iris-tool-fixture:8443/v1");
    await page.getByLabel("服务端密钥引用", { exact: true }).fill("");
    await expect(
      page.getByLabel("模型支持流式", { exact: true }),
    ).toBeChecked();
    await page.getByText("供应商协议参数（高级）", { exact: true }).click();
    await page
      .getByLabel("输出Token参数", { exact: true })
      .selectOption("max_completion_tokens");
    await page
      .getByLabel("JSON约束方式", { exact: true })
      .selectOption("prompt");
    await page
      .getByLabel("供应商扩展参数 JSON", { exact: true })
      .fill('{"temperature":0.2}');
    await page.getByLabel("供应商扩展参数 JSON", { exact: true }).press("Tab");
    await page.getByRole("button", { name: "保存草稿", exact: true }).click();
    await page.getByRole("button", { name: "校验配置", exact: true }).click();
    await expect(page.getByText("✓ 校验通过", { exact: true })).toBeVisible();
    await page.getByRole("button", { name: "发布版本", exact: true }).click();
    await expect(page.getByRole("status")).toContainText("版本已发布");
    await page.getByRole("button", { name: "探测连接", exact: true }).click();
    await expect(page.getByRole("status")).toContainText("模型连接探测完成");
    const saved = await (
      await request.get("/admin/v1/configs/" + config.id)
    ).json();
    const doc = saved.versions.find(
      (v: any) => v.id === saved.published_version_id,
    ).document;
    expect(doc.request_options).toEqual({ temperature: 0.2 });
    expect(doc.token_limit_field).toBe("max_completion_tokens");
    const agent = await admin(request, "/configs", {
      kind: "agent",
      config_key: "ui-private-agent-" + randomUUID(),
      name: "私有模型体验验收",
    });
    ids.push(agent.id);
    const version = await admin(request, "/configs/" + agent.id + "/versions", {
      version_key: "1",
      document: { model: key },
    });
    const checked = await admin(
      request,
      "/configs/" + agent.id + "/versions/" + version.id + "/validate",
      {},
    );
    await admin(
      request,
      "/configs/" + agent.id + "/versions/" + version.id + "/publish",
      { expected_version: version.version, validated_digest: checked.digest },
    );
    await page.goto("/console/playground?agent=" + agent.config_key);
    await page.getByLabel("消息内容", { exact: true }).fill("验证私有兼容模型");
    await page.getByRole("button", { name: "发送", exact: true }).click();
    await expect(page.locator(".message.assistant")).toContainText(
      "私有模型真实协议回复",
    );
    await page.screenshot({
      path: "../.run/private-model/private-model-playground.png",
      fullPage: true,
    });
  } finally {
    for (const id of ids.reverse()) {
      const cfg = await (await request.get("/admin/v1/configs/" + id)).json();
      await admin(
        request,
        "/configs/" + id,
        { status: "inactive", expected_version: cfg.version },
        "PATCH",
      );
    }
  }
});
