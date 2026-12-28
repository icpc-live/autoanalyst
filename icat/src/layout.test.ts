// @vitest-environment jsdom
import { expect, it } from "vitest";
import { TabNode } from "flexlayout-react";
import { loadLayout, preset, presets } from "./layout";
import { matches } from "./Commentary";
import type { Message } from "./feed";

it("round trips all preset geometries without changing panel identities", () => {
  for (const name of Object.keys(presets)) {
    const { model, panels } = loadLayout(preset(name));
    const reloaded = loadLayout({ geometry: model.toJson(), panels });
    const ids: string[] = [];
    reloaded.model.visitNodes((node) => {
      if (node instanceof TabNode) ids.push(node.getId());
    });
    expect(ids).toEqual(Object.keys(panels));
  }
});
it("keeps human notes separate from automatic submission highlights", () => {
  const auto = {
    ruleId: "first",
    content: { priority: "NORMAL", submissionIds: ["102"] },
  } as Message;
  const human = { ...auto, ruleId: null };
  expect(matches(auto, "Important submissions")).toBe(true);
  expect(matches(human, "Important submissions")).toBe(false);
  expect(matches(auto, "High priority")).toBe(false);
  expect(matches(human, "Human commentary")).toBe(true);
  expect(
    matches(
      { ...human, content: { ...human.content, priority: "BREAKING" } },
      "Important events",
    ),
  ).toBe(true);
});
