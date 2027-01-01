import { Model, type IJsonModel } from "flexlayout-react";
import { create } from "zustand";
import { persist } from "zustand/middleware";
import { filters, type Kind } from "./Commentary";

export const kinds = [
  ...filters,
  "Scoreboard",
  "Timeline",
  "Editing activity",
] as const;
export type PanelKind = (typeof kinds)[number];
export type PanelConfig = {
  kind: PanelKind;
  sort?: "Newest" | "Oldest" | "Priority";
  query?: string;
};
export type Panels = Record<string, PanelConfig>;
export const presets: Record<
  string,
  (Kind | "Scoreboard" | "Timeline" | "Editing activity")[][]
> = {
  Classic: [
    ["High priority", "All entries"],
    ["Human commentary", "Important submissions"],
  ],
  "Two columns": [["Important events"], ["Human commentary"]],
  "Scoreboard and commentary": [["Scoreboard"], ["All entries"]],
  Activity: [["Editing activity"], ["Timeline"]],
};
export type Saved = { geometry: IJsonModel; panels: Panels };
type Library = { current?: Saved; named: Record<string, Saved> };
export const library = create<{ contests: Record<string, Library> }>()(
  persist(() => ({ contests: {} }), { name: "icat-layouts", version: 1 }),
);

export function preset(name: string): Saved {
  const panels: Panels = {};
  const columns = presets[name]!;
  return {
    geometry: {
      global: {
        splitterSize: 6,
        tabEnableRename: false,
        tabSetMinWidth: 200,
        tabSetMinHeight: 110,
      },
      layout: {
        type: "row",
        children: columns.map((group, i) => ({
          type: "row",
          children: group.map((kind, j) => {
            const id = name + "-" + i + "-" + j;
            panels[id] = { kind };
            return {
              type: "tabset",
              children: [{ type: "tab", component: "panel", id, name: kind }],
            };
          }),
        })),
      },
    },
    panels,
  };
}
export function loadLayout(saved?: Saved) {
  if (saved)
    try {
      return { model: Model.fromJson(saved.geometry), panels: saved.panels };
    } catch {
      /* Fall back to a known preset. */
    }
  const classic = preset("Classic");
  return { model: Model.fromJson(classic.geometry), panels: classic.panels };
}
