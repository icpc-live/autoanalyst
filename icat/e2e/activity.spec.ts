import { test, expect } from "@playwright/test";

test("captured edits survive outages and time-scoped overrides", async ({
  page,
  request,
}) => {
  const errors: string[] = [];
  page.on("pageerror", (e) => errors.push(e.message));
  const base = "/api/v1/contests/practice";
  await page.goto("/icat/contests/practice/activity?problemId=bridges", {
    waitUntil: "domcontentloaded",
  });
  const path = page.getByText("foxA.cpp", { exact: true });
  await expect(path).toHaveCount(2);
  await expect(page.locator("canvas").first()).toBeVisible();
  await page.getByRole("button", { name: "Zoom in" }).click();
  const zoom = page.getByText("Visible range · 25%");
  await expect(zoom).toBeVisible();
  await page.getByLabel("Inspect interval").selectOption("240000");
  await expect(page.getByText("00:04:00", { exact: true })).toHaveCount(2);
  const revise = async (id: string, problemId: string | null) => {
    const response = await request.put(base + "/file-mappings/" + id, {
      data: {
        teamId: "2",
        path: "foxA.cpp",
        action: "INFER",
        method: "review",
        algorithmVersion: "2",
        configHash: "test",
        evidence: ["foxA.cpp"],
        problemId,
      },
    });
    expect(response.status()).toBe(200);
  };
  await revise("unclassified", null);
  await expect(path).toHaveCount(0);
  await expect(zoom).toBeVisible();
  await revise("reassigned", "bridges");
  await expect(path).toHaveCount(2);
  await expect(zoom).toBeVisible();
  await expect(page.getByLabel("Inspect interval")).toHaveValue("240000");
  await page.getByLabel("Inspect interval").selectOption("420000");
  await expect(
    page.getByRole("link", { name: "Submission #102" }),
  ).toBeVisible();
  await page.screenshot({ path: "build/activity.png" });
  await path.first().click();
  await expect(
    page.getByRole("heading", { name: "Inference history" }),
  ).toBeVisible();
  await expect(page.getByText("IGNORE", { exact: true }).last()).toBeVisible();
  await page.getByLabel("Analyst", { exact: true }).fill("Grace");
  await page.getByRole("button", { name: "Clear override" }).click();
  await expect(page.getByText("CLEAR", { exact: true })).toBeVisible();
  await page.getByLabel("Assign problem").selectOption("bridges");
  await page.getByRole("button", { name: "Assign", exact: true }).click();
  await expect(page.getByText("Manual", { exact: true })).toBeVisible();
  await page.getByRole("button", { name: "Ignore", exact: true }).click();
  await expect(page.getByText("Ignored", { exact: true })).toBeVisible();
  await page.getByRole("button", { name: "Clear override" }).click();
  await expect(page.getByText("CLEAR", { exact: true })).toHaveCount(2);
  await page.getByRole("navigation").getByText("Timeline").click();
  await page.getByLabel("Problem", { exact: true }).selectOption("bridges");
  await expect(path).toHaveCount(3);
  await page.getByLabel("From minute").fill("5");
  await page.getByLabel("Until minute").fill("6");
  await expect(path).toHaveCount(1);
  expect(errors).toEqual([]);
});
