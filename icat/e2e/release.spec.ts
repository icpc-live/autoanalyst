import { execFileSync } from "node:child_process";
import { join } from "node:path";
import { expect, test, type Page } from "@playwright/test";

test("an open tab keeps its draft and both asset sets survive rollback", async ({
  page,
  context,
  request,
}) => {
  const root = process.env.AA_RELEASE_TEST!;
  function deploy(bundle: string, action: string) {
    execFileSync("python3", [
      join(root, bundle, "deploy.py"),
      action,
      "icat",
      "--native",
      "--root",
      join(root, "site"),
    ]);
  }
  const note = (tab: Page) =>
    tab.getByRole("textbox", { name: "Analyst note", exact: true });
  async function open(tab: Page) {
    const response = await tab.goto("/icat/contests/practice/commentary", {
      waitUntil: "domcontentloaded",
    });
    expect(response?.headers()["cache-control"]).toContain("no-cache");
    await expect(note(tab)).toBeVisible();
    return (await tab.locator('script[type="module"]').getAttribute("src"))!;
  }

  const original = await open(page);
  await note(page).fill("Still drafting");
  deploy("web-b", "update");
  const fresh = await context.newPage();
  const next = await open(fresh);
  expect(next).not.toBe(original);
  expect((await request.get(original)).ok()).toBeTruthy();
  await expect(note(page)).toHaveValue("Still drafting");
  deploy("release-a", "rollback");
  expect(await open(fresh)).toBe(original);
  expect((await request.get(next)).ok()).toBeTruthy();
  await expect(note(page)).toHaveValue("Still drafting");
});
