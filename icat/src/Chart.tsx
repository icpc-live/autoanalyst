import { useEffect, useRef, useState } from "react";
import { Link } from "react-router-dom";
import { Button, useComputedColorScheme } from "@mantine/core";
import { init, use as register, type ECharts } from "echarts/core";
import { BarChart, ScatterChart } from "echarts/charts";
import {
  DataZoomComponent,
  GridComponent,
  LegendComponent,
  TooltipComponent,
} from "echarts/components";
import { CanvasRenderer } from "echarts/renderers";
import { type Model, segment } from "./api";
import { useData } from "./live";
import { Team, clock } from "./References";
import css from "./App.module.css";

register([
  BarChart,
  ScatterChart,
  DataZoomComponent,
  GridComponent,
  LegendComponent,
  TooltipComponent,
  CanvasRenderer,
]);
type Report = Model["ActivityReport"];

export default function Chart({
  report,
  duration,
  compact,
}: {
  report: Report;
  duration: number;
  compact: boolean;
}) {
  const container = useRef<HTMLDivElement>(null);
  const chart = useRef<ECharts | null>(null);
  const { root } = useData();
  const theme = useComputedColorScheme("light");
  const [selected, select] = useState<number>();
  const [zoom, setZoom] = useState(100);
  const chosen = report.buckets.find((b) => b.startMs === selected);
  useEffect(() => {
    const element = container.current!;
    const instance = init(element, undefined, { renderer: "canvas" });
    chart.current = instance;
    instance.setOption({
      animation: false,
      grid: { left: 38, right: 26, top: 42, bottom: 66 },
      tooltip: { trigger: "item", renderMode: "richText" },
      xAxis: {
        type: "value",
        axisLabel: {
          formatter: (v: number) => clock(v).slice(0, 5),
          hideOverlap: true,
        },
      },
      yAxis: { type: "value", minInterval: 1 },
      dataZoom: [
        { type: "inside", filterMode: "none" },
        {
          type: "slider",
          bottom: 5,
          height: 21,
          showDetail: false,
          filterMode: "none",
        },
      ],
    });
    instance.on("click", (event) => {
      if (Array.isArray(event.value)) select(Number(event.value[0]));
    });
    instance.on("datazoom", () => {
      const options = instance.getOption().dataZoom as {
        start: number;
        end: number;
      }[];
      const first = options[0];
      if (first) setZoom(Math.round(first.end - first.start));
    });
    const observer = new ResizeObserver(() => instance.resize());
    observer.observe(element);
    return () => {
      observer.disconnect();
      instance.dispose();
      chart.current = null;
    };
  }, []);
  useEffect(() => {
    const color = theme === "dark" ? "#ccd4e4" : "#465572";
    const buckets = report.buckets;
    const first = buckets[0]?.startMs ?? 0;
    const end = (buckets.at(-1)?.startMs ?? 0) + report.bucketMs;
    // Keep the zoom components alive across feed invalidations and resizes.
    chart.current?.setOption({
      legend: { textStyle: { color }, top: 3 },
      xAxis: {
        min: Math.min(0, first),
        max: Math.max(duration, end),
        axisLabel: { color },
      },
      yAxis: {
        axisLabel: { color },
        splitLine: {
          lineStyle: { color: theme === "dark" ? "#444955" : "#e4e8ef" },
        },
      },
      series: [
        {
          type: "bar",
          name: "Edits",
          itemStyle: { color: "#6377de" },
          barMaxWidth: 24,
          barMinWidth: 4,
          data: buckets
            .filter((b) => b.counts.edits)
            .map((b) => [b.startMs, b.counts.edits]),
        },
        {
          type: "scatter",
          name: "Submissions",
          itemStyle: { color: "#0b9876" },
          symbolSize: 11,
          data: buckets
            .filter((b) => b.counts.submissions)
            .map((b) => [b.startMs, b.counts.submissions]),
        },
      ],
      tooltip: {
        formatter: (p: { seriesName: string; value: [number, number] }) =>
          clock(p.value[0]) + " · " + p.seriesName + " " + p.value[1],
      },
    });
  }, [duration, report, theme]);
  return (
    <div className={css.chart}>
      <div className={css.line}>
        <Button
          size="compact-xs"
          variant="light"
          onClick={() =>
            chart.current?.dispatchAction({
              type: "dataZoom",
              start: 0,
              end: 25,
            })
          }
        >
          Zoom in
        </Button>
        <Button
          size="compact-xs"
          variant="subtle"
          onClick={() =>
            chart.current?.dispatchAction({
              type: "dataZoom",
              start: 0,
              end: 100,
            })
          }
        >
          Reset zoom
        </Button>
        <small>Visible range · {zoom}%</small>
        <select
          aria-label="Inspect interval"
          value={selected ?? ""}
          onChange={(e) =>
            select(e.target.value ? Number(e.target.value) : undefined)
          }
        >
          <option value="">Inspect interval</option>
          {report.buckets.map((b) => (
            <option key={b.startMs} value={b.startMs}>
              {clock(b.startMs)} · {b.counts.edits}{" "}
              {b.counts.edits === 1 ? "edit" : "edits"} · {b.counts.submissions}{" "}
              {b.counts.submissions === 1 ? "submission" : "submissions"}
            </option>
          ))}
        </select>
      </div>
      <div
        ref={container}
        role="img"
        aria-label="Edits and submissions by contest time"
        style={{ height: compact ? 185 : 260 }}
      />
      {chosen && (
        <div className={css.line}>
          <time>{clock(chosen.startMs)}</time>
          {chosen.teamIds.map((id) => (
            <Team id={id} key={id} />
          ))}
          {chosen.submissionIds.map((id) => (
            <Link key={id} to={root + "submissions/" + segment(id)}>
              Submission #{id}
            </Link>
          ))}
        </div>
      )}
    </div>
  );
}
