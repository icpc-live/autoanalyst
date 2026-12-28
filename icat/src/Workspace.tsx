import { Activity } from "./Activity";
import "flexlayout-react/style/combined.css";
import { Actions, DockLocation, Layout } from "flexlayout-react";
import { ActionIcon, Button, useComputedColorScheme } from "@mantine/core";
import { Pause, Play, Pin, PinOff, RotateCcw, Save, Plus } from "lucide-react";
import { useState } from "react";
import { Data, useData, type Live } from "./live";
import { Editor, Entry, matches } from "./Commentary";
import { Events, useTimeline } from "./Timeline";
import { Board } from "./Results";
import {
  kinds,
  library,
  loadLayout,
  preset,
  presets,
  type PanelConfig,
  type PanelKind,
  type Saved,
} from "./layout";
import { Reading } from "./Reading";
import type { Model } from "./api";
import css from "./App.module.css";

const weights = { BREAKING: 0, NORMAL: 1, LOW: 2 };

function Panel({
  id,
  config,
  change,
}: {
  id: string;
  config: PanelConfig;
  change: (next: PanelConfig) => void;
}) {
  const live = useData();
  const { kind, sort = "Newest", query = "" } = config;
  const isActivity = kind === "Editing activity" || kind === "Timeline";
  const timeline = useTimeline({}, isActivity);
  const [frozen, pause] = useState<{
    live: Live;
    items?: Model["TimelineItem"][];
  }>();
  const source = frozen?.live ?? live;
  const key = JSON.stringify([live.id, id]);
  const [pins, setPins] = useState<number[]>(() =>
    JSON.parse(sessionStorage.getItem("pins" + key) ?? "[]"),
  );
  function pin(id: number) {
    const next = pins.includes(id)
      ? pins.filter((p) => p !== id)
      : [...pins, id];
    setPins(next);
    sessionStorage.setItem("pins" + key, JSON.stringify(next));
  }
  const search = query.trim().toLowerCase();
  const items = frozen ? frozen.items : timeline.data;
  const log = items?.filter(
    (i) =>
      (kind === "Timeline" || i.observation) &&
      JSON.stringify(i).toLowerCase().includes(search),
  );
  if (sort === "Newest") log?.reverse();
  const messages =
    kind === "Scoreboard" || kind === "Timeline" || kind === "Editing activity"
      ? []
      : [...source.view.messages.values()]
          .filter(
            (m) =>
              matches(m, kind) &&
              [m.content.analystMessage, m.author, m.ruleId].some((s) =>
                s?.toLowerCase().includes(search),
              ),
          )
          .sort(
            (a, b) =>
              Number(pins.includes(b.id)) - Number(pins.includes(a.id)) ||
              (sort === "Priority"
                ? weights[a.content.priority] - weights[b.content.priority]
                : 0) ||
              (sort === "Oldest" ? a.id - b.id : b.id - a.id),
          );
  return (
    <Data.Provider value={source}>
      <div className={css.panel} role="region" aria-label={kind}>
        <div className={css.tools}>
          <select
            value={kind}
            aria-label="Panel content"
            onChange={(e) => {
              pause(undefined);
              change({ kind: e.target.value as PanelKind });
            }}
          >
            {kinds.map((k) => (
              <option key={k}>{k}</option>
            ))}
          </select>
          <input
            value={query}
            placeholder="Filter…"
            aria-label="Filter panel"
            onChange={(e) => change({ ...config, query: e.target.value })}
          />
          {kind !== "Scoreboard" && (
            <select
              aria-label="Sort panel"
              value={sort}
              onChange={(e) =>
                change({
                  ...config,
                  sort: e.target.value as PanelConfig["sort"],
                })
              }
            >
              <option>Newest</option>
              <option>Oldest</option>
              {!isActivity && <option>Priority</option>}
            </select>
          )}
          <Button
            size="compact-xs"
            color={frozen ? "orange" : "gray"}
            variant="light"
            leftSection={frozen ? <Play size={12} /> : <Pause size={12} />}
            onClick={() =>
              pause(frozen ? undefined : { live, items: timeline.data })
            }
          >
            {frozen ? "Resume" : "Pause"}
          </Button>
        </div>
        <Reading panel={key}>
          {kind === "Scoreboard" ? (
            <Board search={query} />
          ) : isActivity ? (
            <>
              {kind === "Editing activity" && (
                <Activity filters={{}} compact paused={!!frozen} />
              )}
              {timeline.error?.message ?? (log && <Events items={log} />)}
            </>
          ) : messages.length ? (
            messages.map((m) => (
              <div key={m.id} data-anchor={m.id} className={css.message}>
                <ActionIcon
                  aria-label={
                    (pins.includes(m.id) ? "Unpin #" : "Pin #") + m.id
                  }
                  size="sm"
                  variant={pins.includes(m.id) ? "light" : "subtle"}
                  color={pins.includes(m.id) ? "indigo" : "gray"}
                  onClick={() => pin(m.id)}
                >
                  {pins.includes(m.id) ? (
                    <PinOff size={13} />
                  ) : (
                    <Pin size={13} />
                  )}
                </ActionIcon>
                <Entry item={m} />
              </div>
            ))
          ) : (
            <div className={css.empty}>No matching entries</div>
          )}
        </Reading>
      </div>
    </Data.Provider>
  );
}

export function Workspace() {
  const { id } = useData();
  const saved = library((s) => s.contests[id]);
  const [{ model, panels }, set] = useState(() => loadLayout(saved?.current));
  const [name, setName] = useState("");
  const [add, setAdd] = useState<PanelKind>("All entries");
  const theme = useComputedColorScheme("light");
  function save(current: Saved, title?: string) {
    library.setState(({ contests }) => {
      const named = contests[id]?.named ?? {};
      return {
        contests: {
          ...contests,
          [id]: {
            current,
            named: title
              ? { ...named, [title]: structuredClone(current) }
              : named,
          },
        },
      };
    });
  }
  function replace(layout: Saved) {
    set(loadLayout(structuredClone(layout)));
    save(layout);
  }
  function snapshot() {
    return { geometry: model.toJson(), panels };
  }
  function insert() {
    const target = model.getActiveTabset() ?? model.getFirstTabSet();
    const key = "tab-" + crypto.getRandomValues(new Uint32Array(2)).join("-");
    const next = { ...panels, [key]: { kind: add } };
    model.doAction(
      Actions.addNode(
        { type: "tab", component: "panel", name: add, id: key },
        target.getId(),
        DockLocation.CENTER,
        -1,
      ),
    );
    set({ model, panels: next });
    save({ geometry: model.toJson(), panels: next });
  }
  return (
    <div className={css.workspace}>
      <div className={css.bar}>
        <select
          aria-label="Load layout"
          value=""
          onChange={(e) => {
            const value = e.target.value;
            replace(
              value.startsWith("saved:")
                ? saved!.named[value.slice(6)]!
                : preset(value),
            );
          }}
        >
          <option value="" disabled>
            Layouts
          </option>
          <optgroup label="Presets">
            {Object.keys(presets).map((p) => (
              <option key={p}>{p}</option>
            ))}
          </optgroup>
          <optgroup label="Saved">
            {Object.keys(saved?.named ?? {}).map((n) => (
              <option key={n} value={"saved:" + n}>
                {n}
              </option>
            ))}
          </optgroup>
        </select>
        <Button
          size="compact-sm"
          variant="subtle"
          leftSection={<RotateCcw size={14} />}
          onClick={() => replace(preset("Classic"))}
        >
          Reset
        </Button>
        <input
          aria-label="Layout name"
          placeholder="Name this layout"
          value={name}
          onChange={(e) => setName(e.target.value)}
        />
        <Button
          size="compact-sm"
          variant="light"
          disabled={!name.trim()}
          leftSection={<Save size={14} />}
          onClick={() => {
            save(snapshot(), name.trim());
            setName("");
          }}
        >
          Save
        </Button>
        <span style={{ flex: 1 }} />
        <select
          aria-label="New panel"
          value={add}
          onChange={(e) => setAdd(e.target.value as PanelKind)}
        >
          {kinds.map((k) => (
            <option key={k}>{k}</option>
          ))}
        </select>
        <Button
          size="compact-sm"
          leftSection={<Plus size={14} />}
          onClick={insert}
        >
          Add panel
        </Button>
      </div>
      <div className={css.dock + " flexlayout__theme_" + theme}>
        <Layout
          model={model}
          onModelChange={() => save(snapshot())}
          factory={(node) => {
            const key = node.getId();
            const config = panels[key];
            if (!config) return null;
            return (
              <Panel
                key={key}
                id={key}
                config={config}
                change={(value) => {
                  if (value.kind !== config.kind)
                    model.doAction(Actions.renameTab(key, value.kind));
                  const next = { ...panels, [key]: value };
                  set({ model, panels: next });
                  save({ geometry: model.toJson(), panels: next });
                }}
              />
            );
          }}
        />
      </div>
      <Editor />
    </div>
  );
}
