import { chromium } from "@playwright/test";
import { readFileSync, mkdirSync } from "node:fs";
import { resolve } from "node:path";

export default async function setup() {
  const root = resolve(import.meta.dirname, "../..");
  mkdirSync(resolve(root, ".run"), { recursive: true });
  const browser = await chromium.launch();
  const page = await browser.newPage();
  await page.goto(
    (process.env.IRIS_TEST_URL || "http://127.0.0.1:8080") + "/console/",
  );
  await page
    .getByLabel("密码", { exact: true })
    .fill(
      readFileSync(resolve(root, ".secrets/admin-password"), "utf8").trim(),
    );
  await page.getByRole("button", { name: "进入工作台", exact: true }).click();
  await page.getByRole("heading", { name: "工作台", exact: true }).waitFor();
  await page
    .context()
    .storageState({ path: resolve(root, ".run/browser-auth.json") });
  await browser.close();
}
