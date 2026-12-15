import { test, expect, type Page } from "@playwright/test";

async function fitsScreen(page: Page) {
  await expect
    .poll(() =>
      page.evaluate(
        () =>
          document.documentElement.scrollWidth <= innerWidth &&
          [...document.querySelectorAll(".overlay-body, .chat-history")].every(
            (el) => el.scrollWidth <= el.clientWidth,
          ),
      ),
    )
    .toBe(true);
}

test.describe("手机工作台", () => {
  test.use({
    isMobile: true,
    hasTouch: true,
    viewport: { width: 390, height: 844 },
  });

  test("首屏、横屏和短视口均可读写，回车换行，切换桌面保留草稿", async ({
    page,
  }) => {
    await page.route("**/playground/runs", (route) => route.abort());
    await page.goto("/console/");
    const input = page.getByLabel("消息内容");
    const send = page.getByRole("button", { name: "发送", exact: true });
    await expect(input).toBeEnabled();
    await expect(input).toHaveCSS("font-size", "16px");
    for (const [width, height] of [
      [320, 568],
      [360, 640],
      [390, 844],
      [430, 932],
      [844, 390],
      [390, 310],
    ]) {
      await page.setViewportSize({ width, height });
      await expect(page.getByLabel("更多操作")).toBeVisible();
      await fitsScreen(page);
      await expect(send).toBeInViewport({ ratio: 1 });
      await expect(input).toBeInViewport({ ratio: 1 });
      expect(
        await page.evaluate(() => document.documentElement.scrollHeight),
      ).toBeLessThanOrEqual(height);
      expect((await send.boundingBox())!.height).toBeGreaterThanOrEqual(44);
      expect(
        (await page.locator(".chat-history").boundingBox())!.height,
      ).toBeGreaterThanOrEqual(height >= 568 ? height * 0.6 : 90);
    }
    await input.fill("第一行");
    await input.press("Enter");
    await expect(input).toHaveValue("第一行\n");
    await input.fill("多行草稿\n".repeat(15));
    await expect(send).toBeInViewport({ ratio: 1 });
    await page.setViewportSize({ width: 1366, height: 768 });
    await expect(page.locator(".playground-head")).toBeVisible();
    await expect(page.getByLabel("更多操作")).toHaveCount(0);
    await expect(input).toHaveValue("多行草稿\n".repeat(15));
    await expect(input).toHaveAttribute("placeholder", /Enter 发送/);
    await expect(send).toBeInViewport({ ratio: 1 });
  });

  test("推荐问题只填草稿，真实和模拟模式有提示，图片限于本地预览", async ({
    page,
  }) => {
    const writes: string[] = [];
    await page.route("**/admin/v1/**", (route) => {
      const req = route.request();
      const path = new URL(req.url()).pathname.slice("/admin/v1".length);
      if (req.method() !== "GET") writes.push(path);
      const data: Record<string, unknown> = {
        "/auth/session": {
          username: "tester",
          grants: [
            "config.read",
            "history.manage",
            "history.read",
            "media.manage",
          ],
        },
        "/configs": {
          items: [
            {
              name: "很长的助手名称".repeat(8),
              config_key: "mobile",
              published_version_id: "v1",
              status: "active",
              published_document: {
                conversation_starters: "第一问\n第二问\n第三问\n第四问",
              },
            },
          ],
        },
        "/media/uploads": { upload_id: "preview" },
        "/media/uploads/preview/complete": { id: "local-only" },
      };
      return route.fulfill({ json: data[path] || {} });
    });
    await page.goto("/console/");
    await expect(page.getByText(/可能写入真实业务数据/)).toBeVisible();
    await expect(page.locator(".chat-starters button")).toHaveCount(3);
    await page.getByText("第二问").tap();
    const input = page.getByLabel("消息内容");
    await expect(input).toHaveValue("第二问");
    await page.getByLabel("更多操作").tap();
    await expect(page.getByText("API 调试")).toHaveCount(0);
    await expect(page.locator(".summary-strip")).toHaveCount(0);
    await page.getByLabel("模拟业务工具").check();
    await page.getByLabel("关闭更多操作").tap();
    await expect(page.getByText(/业务工具暂停执行/)).toBeVisible();
    await expect(input).toHaveValue("第二问");
    await page.locator(".composer input[type=file]").setInputFiles({
      name: "附件".repeat(50) + ".png",
      mimeType: "image/png",
      buffer: Buffer.from(
        "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAQAAAC1HAwCAAAAC0lEQVR42mP8/x8AAwMCAO+jRZkAAAAASUVORK5CYII=",
        "base64",
      ),
    });
    const image = page.locator(".composer img");
    await expect(image).toBeVisible();
    await expect
      .poll(() => image.evaluate((node: HTMLImageElement) => node.naturalWidth))
      .toBe(1);
    await fitsScreen(page);
    expect(writes).toEqual([
      "/media/uploads",
      "/media/uploads/preview/content",
      "/media/uploads/preview/complete",
    ]);
  });

  test("触摸发送一次，键盘只缩小可视区域时仍能查看最新回复、回看和追问", async ({
    page,
  }) => {
    const sent: string[] = [];
    const reply = "故障检查步骤\n\n".repeat(30) + "结束";
    await page.route("**/admin/v1/**", (route) => {
      const request = route.request();
      const path = new URL(request.url()).pathname.slice("/admin/v1".length);
      if (path === "/playground/runs") {
        sent.push(request.postDataJSON().messages[0].content);
        return route.fulfill({
          json: { run_id: "run-phone", session_id: "phone" },
        });
      }
      if (path === "/runs/run-phone/stream")
        return route.fulfill({
          contentType: "text/event-stream",
          body: "event: run.completed\ndata: {}\n\n",
        });
      if (path === "/runs/run-phone")
        return route.fulfill({
          json: {
            id: "run-phone",
            status: "completed",
            run_seq: 1,
            output: { reply },
          },
        });
      if (path === "/runs/run-phone/rounds")
        return route.fulfill({ json: { items: [] } });
      return request.method() === "GET" ? route.continue() : route.abort();
    });
    await page.goto("/console/");
    const input = page.getByLabel("消息内容");
    await input.fill("检查一下");
    await page.getByRole("button", { name: "发送", exact: true }).tap();
    const history = page.locator(".chat-history");
    const bottom = () =>
      history.evaluate(
        (el) => el.scrollHeight - el.scrollTop - el.clientHeight,
      );
    await expect(history).toContainText("结束");
    await expect.poll(bottom).toBeLessThan(3);
    await input.tap();
    // Emulate an overlay keyboard; the layout viewport remains 844px tall.
    async function keyboard(height: number) {
      await page.evaluate((value) => {
        const viewport = window.visualViewport!;
        Object.defineProperty(viewport, "height", {
          configurable: true,
          value,
        });
        viewport.dispatchEvent(new Event("resize"));
      }, height);
    }
    await keyboard(350);
    await expect
      .poll(
        async () => (await page.locator(".mobile-chat").boundingBox())!.height,
      )
      .toBeLessThan(350);
    await expect.poll(bottom).toBeLessThan(3);
    const box = (await input.boundingBox())!;
    expect(box.y + box.height).toBeLessThanOrEqual(350);
    await history.evaluate((el) => (el.scrollTop = 0));
    await keyboard(844);
    await expect
      .poll(
        async () => (await page.locator(".mobile-chat").boundingBox())!.height,
      )
      .toBeGreaterThan(700);
    expect(await history.evaluate((el) => el.scrollTop)).toBe(0);
    await input.fill("下一步");
    await page.setViewportSize({ width: 1366, height: 768 });
    await expect(page.locator(".playground-head")).toBeVisible();
    await input.press("Enter");
    await expect.poll(() => sent).toEqual(["检查一下", "下一步"]);
  });

  test("320px 管理列表、详情及弹窗没有整页横向滚动", async ({ page }) => {
    await page.setViewportSize({ width: 320, height: 568 });
    for (const path of [
      "configs?kind=agent",
      "knowledge",
      "configs?kind=tool",
      "configs?kind=skill",
      "runs",
      "apps",
      "identity",
      "api-debug",
      "tests",
      "api",
    ]) {
      await page.goto("/console/" + path);
      await expect(page.locator("main h1")).toBeVisible();
      await page.waitForLoadState("networkidle");
      await fitsScreen(page);
      if (path === "configs?kind=agent") {
        await page.getByTestId("create-config").tap();
        await expect(page.getByRole("dialog")).toBeInViewport();
        await fitsScreen(page);
        await page.keyboard.press("Escape");
      }
      if (await page.locator(".resource-row").count()) {
        await page.locator(".resource-row").first().tap();
        await expect(
          page
            .locator(".resource-detail, .knowledge-heading, dialog .editor-top")
            .first(),
        ).toBeVisible();
        await fitsScreen(page);
      }
    }
  });
});

test("手机登录字段可读且不限制手势缩放", async ({ page }) => {
  await page.setViewportSize({ width: 320, height: 568 });
  await page.route("**/auth/session", (route) =>
    route.fulfill({ status: 401, json: {} }),
  );
  await page.goto("/console/");
  await expect(page.getByLabel("密码", { exact: true })).toHaveCSS(
    "font-size",
    "16px",
  );
  await expect(page.locator("meta[name=viewport]")).not.toHaveAttribute(
    "content",
    /user-scalable=no|maximum-scale/,
  );
  await fitsScreen(page);
  await expect(page.getByRole("button", { name: "进入工作台" })).toBeInViewport(
    { ratio: 1 },
  );
});

test("知识库长文件名在手机卡片中换行，桌面仍使用表格", async ({ page }) => {
  const title = "specification-" + "A67B".repeat(30) + ".csv";
  await page.route("**/admin/v1/knowledge", (route) =>
    route.fulfill({
      json: {
        items: [
          {
            id: "phone-layout",
            name: "资料库",
            options: {},
            embedding_model: { model_id: "embedding" },
          },
        ],
      },
    }),
  );
  await page.route("**/knowledge/phone-layout/documents", (route) =>
    route.fulfill({
      json: {
        items: [
          {
            id: "spec",
            title,
            import_status: "ready",
            indexed_chunks: 50,
            chunk_count: 50,
          },
        ],
      },
    }),
  );
  await page.setViewportSize({ width: 320, height: 668 });
  await page.goto("/console/knowledge");
  await page.locator(".knowledge-entry").click();
  const table = page.locator(".knowledge-table");
  await expect(table).toContainText(title);
  await expect(table.locator("tbody tr")).toHaveCSS("display", "block");
  await expect(table.locator(".document-actions button")).toHaveCount(3);
  expect(await table.evaluate((el) => el.scrollWidth <= el.clientWidth)).toBe(
    true,
  );
  await fitsScreen(page);
  await page.setViewportSize({ width: 1440, height: 1000 });
  await expect(table.locator("tbody tr")).toHaveCSS("display", "table-row");
  await fitsScreen(page);
});
