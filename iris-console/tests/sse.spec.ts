import { test, expect } from "@playwright/test";
import { randomUUID } from "node:crypto";
for (const multipart of [false, true]) {
  test(`SSE ${multipart ? "文字片段" : "文字"}在模型完成前显示增量并替换草稿`, async ({
    page,
    request,
  }) => {
    const session = await (await request.get("/admin/v1/auth/session")).json();
    const ids: string[] = [];
    async function post(path: string, body: unknown, method = "POST") {
      const r = await request.fetch("/admin/v1" + path, {
        method,
        data: body,
        headers: {
          "X-CSRF-Token": session.csrf_token,
          "Idempotency-Key": randomUUID(),
        },
      });
      expect(r.ok(), await r.text()).toBeTruthy();
      return r.json();
    }
    async function config(kind: string, document: unknown) {
      const key = "ui-stream-" + randomUUID();
      const cfg = await post("/configs", { kind, config_key: key, name: key });
      ids.push(cfg.id);
      const v = await post(`/configs/${cfg.id}/versions`, {
        version_key: "1",
        document,
      });
      const validation = await post(
        `/configs/${cfg.id}/versions/${v.id}/validate`,
        {},
      );
      expect(validation.valid).toBeTruthy();
      await post(`/configs/${cfg.id}/versions/${v.id}/publish`, {
        expected_version: v.version,
        validated_digest: validation.digest,
      });
      return key;
    }
    try {
      const model = await config("model", {
        provider: "mock",
        stream_script: multipart
          ? [
              {
                delay_ms: 400,
                delta: {
                  tool_calls: [
                    {
                      index: 0,
                      id: "final",
                      type: "function",
                      function: {
                        name: "respond",
                        arguments:
                          '{"status":"completed","reply":[{"type":"text","text":"正在',
                      },
                    },
                  ],
                },
              },
              {
                delay_ms: 1100,
                delta: {
                  tool_calls: [{ index: 0, function: { arguments: "流式" } }],
                },
              },
              {
                delay_ms: 1100,
                delta: {
                  tool_calls: [
                    { index: 0, function: { arguments: '回复"}]}' } },
                  ],
                },
              },
            ]
          : [
              { delay_ms: 400, delta: { content: "正在" } },
              { delay_ms: 1100, delta: { content: "流式" } },
              { delay_ms: 1100, delta: { content: "回复" } },
            ],
        script: [
          {
            role: "assistant",
            tool_calls: [
              {
                id: "final",
                type: "function",
                function: {
                  name: "respond",
                  arguments: JSON.stringify({
                    status: "completed",
                    reply: multipart
                      ? [{ type: "text", text: "正在流式回复" }]
                      : "正在流式回复",
                  }),
                },
              },
            ],
          },
        ],
      });
      const agent = await config("agent", {
        instructions: "stream",
        model,
        builtin_tools: ["respond"],
      });
      await page.goto("/console/playground");
      await page.getByLabel("对话 Agent", { exact: true }).selectOption(agent);
      await page.getByLabel("消息内容", { exact: true }).fill("验证 SSE");
      await page.getByRole("button", { name: "发送", exact: true }).click();
      await expect(page.getByTestId("streaming-reply")).toContainText("正在");
      await expect(page.getByTestId("streaming-reply")).toContainText("生成");
      await expect(page.locator(".message.assistant")).toContainText(
        "正在流式回复",
      );
      await expect(page.getByTestId("streaming-reply")).toHaveCount(0);
      await expect(
        page.locator(".message.assistant .bubble"),
      ).not.toContainText("resource_ref");
      await expect(
        page.locator(".message.assistant .bubble"),
      ).not.toContainText('"type"');
      await page.screenshot({
        path: "../.run/screenshots/sse-final.png",
        fullPage: true,
      });
    } finally {
      for (const id of ids) {
        const cfg = await (await request.get("/admin/v1/configs/" + id)).json();
        await post(
          "/configs/" + id,
          { expected_version: cfg.version, status: "inactive" },
          "PATCH",
        );
      }
    }
  });
}
