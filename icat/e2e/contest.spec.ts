import { test, expect } from "@playwright/test";
import batch from "../../api/src/test/resources/contracts/v1/edit-batch.json" with { type: "json" };
const root = "/icat/contests/practice/";
const internal = "/api/v1/contests/practice";
const broadcast = process.env.BROADCAST_API!;
const rehearsal = process.env.AA_CONTEST_REHEARSAL === "1";

async function stream() {
  const response = await fetch(broadcast + "/event-feed", {
    signal: AbortSignal.timeout(60000),
  });
  expect(response.headers.get("Content-Type")).toContain(
    "application/x-ndjson",
  );
  const reader = response
    .body!.pipeThrough(new TextDecoderStream())
    .getReader();
  let buffer = "";
  return {
    close: () => reader.cancel(),
    next: async () => {
      while (true) {
        const index = buffer.indexOf("\n");
        if (index < 0) {
          const result = await reader.read();
          if (result.done) throw Error("Broadcast disconnected");
          buffer += result.value;
          continue;
        }
        const line = buffer.slice(0, index).trim();
        buffer = buffer.slice(index + 1);
        if (!line) continue;
        const event = JSON.parse(line);
        expect(event.type).toBe("commentary");
        expect(event.id).toEqual(event.data.id);
        return event.data;
      }
    },
  };
}

test("analysts follow one contest through standings, edits, commentary and corrections", async ({
  page,
  request,
}) => {
  const errors: string[] = [];
  page.on("pageerror", (error) => errors.push(error.message));
  const feeds: string[] = [];
  page.on("request", (r) => {
    if (r.url().includes("/analysis-feed")) feeds.push(r.url());
  });
  const navigate = (name: string) =>
    page
      .getByRole("navigation")
      .getByRole("link", { name, exact: true })
      .click();
  const heading = page.getByRole("heading", { level: 1 }).first();
  const note = page.getByRole("textbox", { name: "Analyst note", exact: true });
  const region = (name: string) =>
    page.getByRole("region", { name, exact: true });
  const all = region("All entries");
  const human = region("Human commentary");
  const button = (name: string) =>
    page.getByRole("button", { name, exact: true });
  await page.goto(root + "status", { waitUntil: "domcontentloaded" });
  await expect(heading).toHaveText("Contest status");
  await expect(page.getByText("Live", { exact: true })).toBeVisible();
  await expect(page.getByText("Connected", { exact: true })).toBeVisible();
  await expect(page.getByText(/Committed 5 of 5 · Lag 0/)).toHaveCount(
    rehearsal ? 2 : 1,
  );
  await expect(page.getByText(/Revision \d+ · Through 5 of 5/)).toBeVisible();
  await navigate("Scoreboard");
  const rows = page.locator("tbody tr");
  await expect(rows).toHaveCount(2);
  await expect(rows.nth(0).locator("td")).toHaveText([
    "1",
    /South/,
    "1",
    "7",
    /First.*1 attempt/,
  ]);
  await expect(rows.nth(1).locator("td")).toHaveText([
    "2",
    /North/,
    "1",
    "32",
    /2 attempts/,
  ]);
  await page.getByLabel("Find a team").fill("South");
  await rows.getByRole("link", { name: /South/ }).click();
  await expect(heading).toContainText("South University");
  await expect(page.getByText("Accepted", { exact: true })).toHaveCount(1);
  await page.goBack({ waitUntil: "domcontentloaded" });
  await expect(page.getByLabel("Find a team")).toHaveValue("South");
  await page.getByRole("link", { name: "A", exact: true }).click();
  await expect(heading).toContainText("Bridges");
  await expect(
    page.getByText(/Submissions · 3.*Teams solved · 2/),
  ).toBeVisible();
  await expect(page.getByText("Wrong Answer", { exact: true })).toHaveCount(1);
  await expect(page.getByText("Accepted", { exact: true })).toHaveCount(2);
  await page.getByRole("link", { name: "#101", exact: true }).click();
  await expect(page.getByText("Verdict history")).toBeVisible();
  await expect(page.getByText("Wrong Answer")).toHaveCount(2);
  await navigate("Timeline");
  await page.getByLabel("Team", { exact: true }).selectOption("2");
  await page.getByLabel("Problem", { exact: true }).selectOption("bridges");
  // In the release rehearsal the running collector supplies A.cpp from Git.
  if (!rehearsal)
    for (let i = 0; i < 2; i++)
      expect(
        (
          await request.put(internal + "/edit-batches/replay", { data: batch })
        ).ok(),
      ).toBeTruthy();
  await expect(page.getByText("A.cpp")).toHaveCount(1);
  await navigate("Workspace");
  await expect(page.getByRole("region")).toHaveCount(4);
  await expect(region("High priority")).toContainText("first team to solve");
  await expect(region("Important submissions")).toContainText(
    "first team to solve",
  );
  await page.getByRole("textbox", { name: "Analyst", exact: true }).fill("Ada");
  await note.fill("Watch #t2 on #pA");
  await navigate("Commentary");
  await expect(note).toHaveValue("Watch #t2 on #pA");
  await navigate("Workspace");
  await all.getByRole("button", { name: "Pause" }).press("Enter");
  await human.getByLabel("Filter panel").fill("Watch");
  const feed = await stream();
  try {
    const initial: { message: string; submission_ids: string[] }[] = [];
    for (let i = 0; i < (rehearsal ? 9 : 8); i++)
      initial.push(await feed.next());
    if (rehearsal)
      expect(
        initial.find((i) => i.message.includes("very short change"))
          ?.submission_ids,
      ).toContain("103");
    expect(initial.map((i) => i.message)).toEqual(
      expect.arrayContaining([
        "Contest has started",
        "Contest is now over",
        "All problems have now been solved",
        "All teams have solved at least one problem",
        "{team:1} fails its first attempt on {problem:bridges} due to WA",
      ]),
    );
    await expect(all).toContainText("fails its first attempt");
    expect(
      initial.find((i) => i.message.includes("first team to solve"))
        ?.submission_ids,
    ).toEqual(["102"]);
    await button("Post note").click();
    await expect(human).toContainText("Watch South");
    await expect(all).not.toContainText("Watch South");
    const event = await feed.next();
    expect(event.message).toBe("Watch {team:2} on {problem:bridges}");
    const item = async () =>
      await (await request.get(broadcast + "/commentary/" + event.id)).json();
    expect(await item()).toEqual(event);
    expect(
      (await (await request.get(broadcast + "/commentary")).json()).filter(
        (m: { tags: string[] }) => m.tags.includes("human"),
      ),
    ).toEqual([event]);
    await all.getByRole("button", { name: "Resume" }).click();
    await expect(all).toContainText("Watch South");

    await page.screenshot({ path: "build/workspace.png" });
    const scroller = all.getByTestId("reading");
    await scroller.evaluate((element) => {
      element.scrollTop = 30;
      element.dispatchEvent(new Event("scroll"));
    });
    await expect
      .poll(() => scroller.evaluate((e) => e.scrollTop))
      .toBeGreaterThan(0);
    await navigate("Status");
    await expect(heading).toHaveText("Contest status");
    await navigate("Workspace");
    await expect
      .poll(() => scroller.evaluate((e) => e.scrollTop))
      .toBeGreaterThan(0);
    const divider = page.locator(".flexlayout__splitter").first();
    const rect = (await divider.boundingBox())!;
    const x = rect.x + rect.width / 2,
      y = rect.y + rect.height / 2;
    await page.mouse.move(x, y);
    await page.mouse.down();
    await page.mouse.move(x + 35, y + 35, { steps: 5 });
    await page.mouse.up();
    await expect.poll(() => divider.boundingBox()).not.toEqual(rect);
    await page.getByLabel("New panel").selectOption("Scoreboard");
    await button("Add panel").click();
    await expect(region("Scoreboard").getByRole("table")).toBeVisible();
    await page
      .locator(".flexlayout__tab_button")
      .filter({ hasText: "Scoreboard" })
      .getByTitle("Close")
      .click();
    await expect(region("Scoreboard")).toHaveCount(0);

    expect(feeds).toHaveLength(1);
    await human.getByLabel("Sort panel").selectOption("Oldest");
    await human.getByRole("button", { name: /Pin #/ }).click();
    await page.getByLabel("Layout name").fill("Press box");
    await button("Save").click();
    await page.getByLabel("Load layout").selectOption({ label: "Two columns" });
    await expect(page.getByRole("region")).toHaveCount(2);
    await page.getByLabel("Load layout").selectOption({ label: "Press box" });
    await expect(human.getByLabel("Filter panel")).toHaveValue("Watch");
    await page.reload({ waitUntil: "domcontentloaded" });
    await expect(human.getByLabel("Sort panel")).toHaveValue("Oldest");
    await expect(human.getByRole("button", { name: /Unpin #/ })).toBeVisible();
    expect(feeds).toHaveLength(2);
    await button("Reset").click();
    await expect(human.getByLabel("Filter panel")).toHaveValue("");
    await human.getByRole("link", { name: /v1/ }).click();
    await expect(button("Save revision")).toBeVisible();
    await expect(note).toHaveValue("Watch #t2 on #pA");
    await note.fill("Updated #t2 on #pA");
    await expect(note).toHaveValue("Updated #t2 on #pA");
    await button("Save revision").click();
    await expect(page.getByText("Saved #" + event.id + " · v2")).toBeVisible();
    const revised = await feed.next();
    expect(revised.message).toBe("Updated {team:2} on {problem:bridges}");
    expect(await item()).toEqual(revised);
    await note.fill("Unsent draft #t2");
    const response = await request.put(internal + "/commentary/" + event.id, {
      data: {
        requestId: "other-analyst",
        author: "Grace",
        expectedRevision: 2,
        note: { message: "Second update #t2", contestTimeMs: 1000 },
      },
    });
    expect(response.ok()).toBeTruthy();
    await expect(button("Keep draft against v3")).toBeVisible();
    await expect(note).toHaveValue("Unsent draft #t2");
    await feed.next();
    await button("Keep draft against v3").click();
    await button("Withdraw").click();
    await expect(button("Restore")).toBeVisible();
    expect((await feed.next()).message).toContain("withdrawn");
    await button("Restore").click();
    await expect(button("Save revision")).toBeVisible();
    expect((await feed.next()).message).toBe("Second update {team:2}");
    await page.goto(root + "teams/2", { waitUntil: "domcontentloaded" });
    await expect(page.getByText("A.cpp")).toBeVisible();
    await expect(page.locator("article")).toContainText([
      /Second update South/,
    ]);
    await page.goto(root + "problems/bridges", {
      waitUntil: "domcontentloaded",
    });
    await expect(page.getByText("A.cpp")).toHaveCount(1);
    expect(errors).toEqual([]);
  } finally {
    await feed.close();
  }
});
