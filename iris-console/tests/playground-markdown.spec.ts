import { expect, test } from "@playwright/test";

test("工作台增量、完成和历史消息使用同一 Markdown 排版，原文与结构化数据保持分离", async ({
  page,
}) => {
  const question = "**原始输入**";
  const code = "const text = '" + "a".repeat(160) + "';";
  const draft = "## 方案\n\n**要点**\n\n```js\n" + code;
  const reply = [
    draft,
    "```",
    "",
    "| 项目 | 说明 | 状态 | 时间 | 负责人 |",
    "| --- | --- | --- | --- | --- |",
    "| A | B | C | D | E |",
    "",
    "- [文档](https://example.org/)",
    "- [无效链接](javascript:alert)",
    "- ![图片](https://example.org/image.png)",
    "",
    "<img src=x onerror=alert(1)>",
  ].join("\n");
  const result = { value: "**原始数据**" };
  const run = {
    id: "md-run",
    run_seq: 1,
    status: "completed",
    result: { reply, result },
  };
  let complete = false;
  await page.route("**/admin/v1/**", async (route) => {
    const path = new URL(route.request().url()).pathname.slice(
      "/admin/v1".length,
    );
    if (path === "/runs/md-run/stream") {
      // A short reconnect lets the test inspect the unfinished fenced block.
      return route.fulfill({
        contentType: "text/event-stream",
        body:
          "retry: 200\n" +
          (complete
            ? "event: run.completed\ndata: {}\n\n"
            : "event: reply.reset\ndata: {}\n\nevent: reply.delta\ndata: " +
              JSON.stringify({ delta: draft.slice(0, 9) }) +
              "\n\nevent: reply.delta\ndata: " +
              JSON.stringify({ delta: draft.slice(9) }) +
              "\n\n"),
      });
    }
    const responses: Record<string, unknown> = {
      "/auth/session": {
        csrf_token: "fixture",
        username: "tester",
        grants: ["config.read", "history.read", "history.manage"],
      },
      "/configs": {
        items: [
          {
            config_key: "demo",
            name: "Demo",
            status: "active",
            published_version_id: "v1",
          },
        ],
      },
      "/playground/runs": { session_id: "md-session", run_id: run.id },
      "/runs/md-run": complete
        ? { ...run, output: run.result }
        : { ...run, status: "running" },
      "/sessions/md-session": { agent_key: "demo" },
      "/sessions/md-session/runs": { items: [run] },
      "/sessions/md-session/messages": {
        items: [
          { actor: "user", run_id: run.id, parts: question },
          {
            actor: "assistant",
            run_id: run.id,
            parts: [{ type: "text", text: reply }],
          },
        ],
      },
    };
    return route.fulfill({ json: responses[path] ?? { items: [] } });
  });
  await page.setViewportSize({ width: 1024, height: 600 });
  await page.goto("/console/playground");
  await page.getByLabel("消息内容", { exact: true }).fill(question);
  await page.getByRole("button", { name: "发送", exact: true }).click();
  const stream = page.getByTestId("streaming-reply");
  await expect(stream.locator("strong")).toHaveText("要点");
  await expect(stream.locator("pre code")).toHaveText(code);
  complete = true;
  await expect(stream).toHaveCount(0);
  const body = page.locator(".message.assistant .reply-markdown");
  async function checkReply() {
    await expect(body.locator("h2")).toHaveText("方案");
    await expect(body.getByRole("link", { name: "图片" })).toHaveAttribute(
      "href",
      "https://example.org/image.png",
    );
    await expect(body.locator("td")).toHaveCount(5);
    await expect(body.locator("pre code")).toHaveText(code);
    await expect(body.getByRole("link", { name: "文档" })).toHaveAttribute(
      "rel",
      "noopener noreferrer",
    );
    await expect(
      body.locator("img, [onerror], a[href^='javascript:']"),
    ).toHaveCount(0);
    await expect(body).toContainText("<img src=x onerror=alert(1)>");
    await expect(page.locator(".message.user .bubble")).toHaveText(question);
    await expect(page.getByTestId("json-result")).toContainText(result.value);
    expect(
      await page
        .locator(".chat-history")
        .evaluate((el) => el.scrollWidth <= el.clientWidth),
    ).toBe(true);
  }
  await checkReply();
  await page.setViewportSize({ width: 390, height: 844 });
  await page.reload();
  await checkReply();
  for (const selector of ["pre", "table"])
    expect(
      await body
        .locator(selector)
        .evaluate((el) => el.scrollWidth > el.clientWidth),
    ).toBe(true);
});
