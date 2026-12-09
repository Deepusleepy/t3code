#!/usr/bin/env node
// @effect-diagnostics nodeBuiltinImport:off globalConsole:off globalJsonInEffect:off - aggregates bench.ts output files.
/**
 * Perf lab: turns each app's raw.json into results.md and results.json (median, p90, min, max).
 * Usage: node scripts/perf/report.ts --dir perf-results [--meta meta.json]
 */
import * as NodeFS from "node:fs";
import * as NodePath from "node:path";

const dirIndex = process.argv.indexOf("--dir");
const dir = NodePath.resolve(dirIndex >= 0 ? process.argv[dirIndex + 1]! : "perf-results");
const metaIndex = process.argv.indexOf("--meta");
const meta =
  metaIndex >= 0 && NodeFS.existsSync(process.argv[metaIndex + 1]!)
    ? JSON.parse(NodeFS.readFileSync(process.argv[metaIndex + 1]!, "utf8"))
    : {};

type Sample = Record<string, unknown>;
interface Raw {
  readonly app: string;
  readonly apkBytes: number;
  readonly samples: Record<string, Sample[]>;
  readonly notes: string[];
  readonly server?: unknown;
}

const raws: Raw[] = [];
for (const name of ["mobile", "nitro", "mobile-variant"]) {
  const file = NodePath.join(dir, name, "raw.json");
  if (NodeFS.existsSync(file))
    raws.push({ ...JSON.parse(NodeFS.readFileSync(file, "utf8")), app: name });
}

interface Stats {
  readonly n: number;
  readonly missing: number;
  readonly median: number | null;
  readonly p90: number | null;
  readonly min: number | null;
  readonly max: number | null;
}

/** Median (mean of the middle two for even n) and nearest-rank p90. */
export function stats(values: ReadonlyArray<unknown>): Stats {
  const numbers = values.filter(
    (value): value is number => typeof value === "number" && Number.isFinite(value),
  );
  const sorted = [...numbers].sort((a, b) => a - b);
  const n = sorted.length;
  const missing = values.length - n;
  if (n === 0) return { n, missing, median: null, p90: null, min: null, max: null };
  const median = n % 2 === 1 ? sorted[(n - 1) / 2]! : (sorted[n / 2 - 1]! + sorted[n / 2]!) / 2;
  const p90 = sorted[Math.min(n - 1, Math.ceil(0.9 * n) - 1)]!;
  return { n, missing, median, p90, min: sorted[0]!, max: sorted[n - 1]! };
}

interface Row {
  readonly section: string;
  readonly label: string;
  readonly metric: string;
  readonly field: string;
  readonly unit: string;
  readonly transform?: (value: number) => number;
}

const THREADS = [
  ["short", "short thread (4 msgs)"],
  ["rows400", "400-msg thread"],
  ["rows3000", "3,000-msg thread"],
  ["markdown", "20 KB markdown reply"],
] as const;

const rows: Row[] = [
  {
    section: "Startup",
    label: "Cold start TTID (am start -W TotalTime)",
    metric: "cold_start",
    field: "totalTime",
    unit: "ms",
  },
  {
    section: "Startup",
    label: "Cold start to Home rows (START -> home-rows marker)",
    metric: "cold_start",
    field: "homeContentMs",
    unit: "ms",
  },
  {
    section: "Startup",
    label: "Process start to Home rows",
    metric: "cold_start",
    field: "homeContentFromProcMs",
    unit: "ms",
  },
  ...THREADS.map(([key, label]) => ({
    section:
      "Thread open, process alive (in-app thread-rows marker; fires before the draw, see notes)",
    label: `${label}: first open after launch`,
    metric: `thread_open_first_${key}`,
    field: "rowsMs",
    unit: "ms",
  })),
  ...THREADS.map(([key, label]) => ({
    section:
      "Thread open, process alive (in-app thread-rows marker; fires before the draw, see notes)",
    label: `${label}: reopen (cached)`,
    metric: `thread_open_cached_${key}`,
    field: "rowsMs",
    unit: "ms",
  })),
  ...THREADS.map(([key, label]) => ({
    section: "Thread open after process death (in-app marker / TTID)",
    label: `${label}: link -> thread-rows marker`,
    metric: `thread_open_killed_${key}`,
    field: "rowsMs",
    unit: "ms",
  })),
  ...THREADS.map(([key, label]) => ({
    section: "Thread open after process death (in-app marker / TTID)",
    label: `${label}: TTID`,
    metric: `thread_open_killed_${key}`,
    field: "totalTime",
    unit: "ms",
  })),
  {
    section: "Jank: scrolling 3,000-msg thread",
    label: "Janky frames",
    metric: "jank_scroll_rows3000",
    field: "jankyPercent",
    unit: "%",
  },
  {
    section: "Jank: scrolling 3,000-msg thread",
    label: "Frame time p50",
    metric: "jank_scroll_rows3000",
    field: "p50",
    unit: "ms",
  },
  {
    section: "Jank: scrolling 3,000-msg thread",
    label: "Frame time p90",
    metric: "jank_scroll_rows3000",
    field: "p90",
    unit: "ms",
  },
  {
    section: "Jank: scrolling 3,000-msg thread",
    label: "Frame time p99",
    metric: "jank_scroll_rows3000",
    field: "p99",
    unit: "ms",
  },
  {
    section: "Jank: scrolling 3,000-msg thread",
    label: "Frames rendered",
    metric: "jank_scroll_rows3000",
    field: "totalFrames",
    unit: "",
  },
  {
    section: "Jank: scrolling 3,000-msg thread",
    label: "framestats: frames",
    metric: "jank_scroll_rows3000",
    field: "fsFrames",
    unit: "",
  },
  {
    section: "Jank: scrolling 3,000-msg thread",
    label: "framestats: frames per second of wall time",
    metric: "jank_scroll_rows3000",
    field: "fsFps",
    unit: "fps",
  },
  {
    section: "Jank: scrolling 3,000-msg thread",
    label: "framestats: frames past deadline",
    metric: "jank_scroll_rows3000",
    field: "fsJankPct",
    unit: "%",
  },
  {
    section: "Jank: scrolling 3,000-msg thread",
    label: "framestats: frames whose UI-thread part > 16.7 ms",
    metric: "jank_scroll_rows3000",
    field: "fsUiOver16Pct",
    unit: "%",
  },
  {
    section: "Jank: scrolling 3,000-msg thread",
    label: "framestats: frame total p50",
    metric: "jank_scroll_rows3000",
    field: "fsTotalP50",
    unit: "ms",
  },
  {
    section: "Jank: scrolling 3,000-msg thread",
    label: "framestats: frame total p90",
    metric: "jank_scroll_rows3000",
    field: "fsTotalP90",
    unit: "ms",
  },
  {
    section: "Jank: scrolling 3,000-msg thread",
    label: "framestats: frame total p99",
    metric: "jank_scroll_rows3000",
    field: "fsTotalP99",
    unit: "ms",
  },
  {
    section: "Jank: scrolling 3,000-msg thread",
    label: "framestats: UI-thread part p50",
    metric: "jank_scroll_rows3000",
    field: "fsUiP50",
    unit: "ms",
  },
  {
    section: "Jank: scrolling 3,000-msg thread",
    label: "framestats: UI-thread part p90",
    metric: "jank_scroll_rows3000",
    field: "fsUiP90",
    unit: "ms",
  },
  {
    section: "Jank: scrolling 3,000-msg thread",
    label: "framestats: UI-thread part p99",
    metric: "jank_scroll_rows3000",
    field: "fsUiP99",
    unit: "ms",
  },
  {
    section: "Jank: scrolling 3,000-msg thread",
    label: "framestats: RenderThread part p50",
    metric: "jank_scroll_rows3000",
    field: "fsRenderP50",
    unit: "ms",
  },
  {
    section: "Jank: scrolling 3,000-msg thread",
    label: "framestats: RenderThread part p90",
    metric: "jank_scroll_rows3000",
    field: "fsRenderP90",
    unit: "ms",
  },
  {
    section: "Jank: scrolling 3,000-msg thread",
    label: "framestats: swap+GPU part p50",
    metric: "jank_scroll_rows3000",
    field: "fsGpuP50",
    unit: "ms",
  },
  {
    section: "Jank: scrolling 3,000-msg thread",
    label: "framestats: swap+GPU part p90",
    metric: "jank_scroll_rows3000",
    field: "fsGpuP90",
    unit: "ms",
  },
  {
    section: "Jank: streaming 20 KB reply",
    label: "Janky frames",
    metric: "jank_stream",
    field: "jankyPercent",
    unit: "%",
  },
  {
    section: "Jank: streaming 20 KB reply",
    label: "Frame time p50",
    metric: "jank_stream",
    field: "p50",
    unit: "ms",
  },
  {
    section: "Jank: streaming 20 KB reply",
    label: "Frame time p90",
    metric: "jank_stream",
    field: "p90",
    unit: "ms",
  },
  {
    section: "Jank: streaming 20 KB reply",
    label: "Frame time p99",
    metric: "jank_stream",
    field: "p99",
    unit: "ms",
  },
  {
    section: "Jank: streaming 20 KB reply",
    label: "Frames rendered",
    metric: "jank_stream",
    field: "totalFrames",
    unit: "",
  },
  {
    section: "Jank: streaming 20 KB reply",
    label: "Stream wall time (server)",
    metric: "jank_stream",
    field: "streamMs",
    unit: "ms",
  },
  {
    section: "Jank: streaming 20 KB reply",
    label: "framestats: frames",
    metric: "jank_stream",
    field: "fsFrames",
    unit: "",
  },
  {
    section: "Jank: streaming 20 KB reply",
    label: "framestats: frames per second of wall time",
    metric: "jank_stream",
    field: "fsFps",
    unit: "fps",
  },
  {
    section: "Jank: streaming 20 KB reply",
    label: "framestats: frames past deadline",
    metric: "jank_stream",
    field: "fsJankPct",
    unit: "%",
  },
  {
    section: "Jank: streaming 20 KB reply",
    label: "framestats: frames whose UI-thread part > 16.7 ms",
    metric: "jank_stream",
    field: "fsUiOver16Pct",
    unit: "%",
  },
  {
    section: "Jank: streaming 20 KB reply",
    label: "framestats: frame total p50",
    metric: "jank_stream",
    field: "fsTotalP50",
    unit: "ms",
  },
  {
    section: "Jank: streaming 20 KB reply",
    label: "framestats: frame total p90",
    metric: "jank_stream",
    field: "fsTotalP90",
    unit: "ms",
  },
  {
    section: "Jank: streaming 20 KB reply",
    label: "framestats: frame total p99",
    metric: "jank_stream",
    field: "fsTotalP99",
    unit: "ms",
  },
  {
    section: "Jank: streaming 20 KB reply",
    label: "framestats: UI-thread part p50",
    metric: "jank_stream",
    field: "fsUiP50",
    unit: "ms",
  },
  {
    section: "Jank: streaming 20 KB reply",
    label: "framestats: UI-thread part p90",
    metric: "jank_stream",
    field: "fsUiP90",
    unit: "ms",
  },
  {
    section: "Jank: streaming 20 KB reply",
    label: "framestats: UI-thread part p99",
    metric: "jank_stream",
    field: "fsUiP99",
    unit: "ms",
  },
  {
    section: "Jank: streaming 20 KB reply",
    label: "framestats: RenderThread part p50",
    metric: "jank_stream",
    field: "fsRenderP50",
    unit: "ms",
  },
  {
    section: "Jank: streaming 20 KB reply",
    label: "framestats: RenderThread part p90",
    metric: "jank_stream",
    field: "fsRenderP90",
    unit: "ms",
  },
  {
    section: "Jank: streaming 20 KB reply",
    label: "framestats: swap+GPU part p50",
    metric: "jank_stream",
    field: "fsGpuP50",
    unit: "ms",
  },
  {
    section: "Jank: streaming 20 KB reply",
    label: "framestats: swap+GPU part p90",
    metric: "jank_stream",
    field: "fsGpuP90",
    unit: "ms",
  },
  {
    section: "Resume",
    label: "After 10 s in background: launcher TotalTime",
    metric: "resume_background_10s",
    field: "totalTime",
    unit: "ms",
  },
  {
    section: "Resume",
    label: "After am kill: launcher TotalTime",
    metric: "resume_after_kill",
    field: "totalTime",
    unit: "ms",
  },
  {
    section: "Resume",
    label: "After am kill: START -> same thread's rows",
    metric: "resume_after_kill",
    field: "threadRowsMs",
    unit: "ms",
  },
  {
    section: "Resume",
    label: "After am kill: START -> Home rows",
    metric: "resume_after_kill",
    field: "homeRowsMs",
    unit: "ms",
  },
  {
    section:
      "Visually complete (screen captures; START -> content band stable for good, and -> first capture matching it)",
    label: "cold start -> Home visually complete",
    metric: "visual_cold_home",
    field: "visualMs",
    unit: "ms",
  },
  {
    section:
      "Visually complete (screen captures; START -> content band stable for good, and -> first capture matching it)",
    label: "cold start -> Home first capture already matching the final screen",
    metric: "visual_cold_home",
    field: "visualFirstMs",
    unit: "ms",
  },
  {
    section:
      "Visually complete (screen captures; START -> content band stable for good, and -> first capture matching it)",
    label: "cold start: home-rows marker in the same runs",
    metric: "visual_cold_home",
    field: "markerMs",
    unit: "ms",
  },
  {
    section:
      "Visually complete (screen captures; START -> content band stable for good, and -> first capture matching it)",
    label: "short thread: first open after launch, visually complete",
    metric: "visual_thread_first_short",
    field: "visualMs",
    unit: "ms",
  },
  {
    section:
      "Visually complete (screen captures; START -> content band stable for good, and -> first capture matching it)",
    label: "short thread: first open after launch, first capture already matching the final screen",
    metric: "visual_thread_first_short",
    field: "visualFirstMs",
    unit: "ms",
  },
  {
    section:
      "Visually complete (screen captures; START -> content band stable for good, and -> first capture matching it)",
    label: "short thread: reopen (cached), visually complete",
    metric: "visual_thread_cached_short",
    field: "visualMs",
    unit: "ms",
  },
  {
    section:
      "Visually complete (screen captures; START -> content band stable for good, and -> first capture matching it)",
    label: "short thread: reopen (cached), first capture already matching the final screen",
    metric: "visual_thread_cached_short",
    field: "visualFirstMs",
    unit: "ms",
  },
  {
    section:
      "Visually complete (screen captures; START -> content band stable for good, and -> first capture matching it)",
    label: "short thread: reopen (cached), marker in the same runs",
    metric: "visual_thread_cached_short",
    field: "markerMs",
    unit: "ms",
  },
  {
    section:
      "Visually complete (screen captures; START -> content band stable for good, and -> first capture matching it)",
    label: "400-msg thread: first open after launch, visually complete",
    metric: "visual_thread_first_rows400",
    field: "visualMs",
    unit: "ms",
  },
  {
    section:
      "Visually complete (screen captures; START -> content band stable for good, and -> first capture matching it)",
    label:
      "400-msg thread: first open after launch, first capture already matching the final screen",
    metric: "visual_thread_first_rows400",
    field: "visualFirstMs",
    unit: "ms",
  },
  {
    section:
      "Visually complete (screen captures; START -> content band stable for good, and -> first capture matching it)",
    label: "400-msg thread: reopen (cached), visually complete",
    metric: "visual_thread_cached_rows400",
    field: "visualMs",
    unit: "ms",
  },
  {
    section:
      "Visually complete (screen captures; START -> content band stable for good, and -> first capture matching it)",
    label: "400-msg thread: reopen (cached), first capture already matching the final screen",
    metric: "visual_thread_cached_rows400",
    field: "visualFirstMs",
    unit: "ms",
  },
  {
    section:
      "Visually complete (screen captures; START -> content band stable for good, and -> first capture matching it)",
    label: "400-msg thread: reopen (cached), marker in the same runs",
    metric: "visual_thread_cached_rows400",
    field: "markerMs",
    unit: "ms",
  },
  {
    section:
      "Visually complete (screen captures; START -> content band stable for good, and -> first capture matching it)",
    label: "3,000-msg thread: first open after launch, visually complete",
    metric: "visual_thread_first_rows3000",
    field: "visualMs",
    unit: "ms",
  },
  {
    section:
      "Visually complete (screen captures; START -> content band stable for good, and -> first capture matching it)",
    label:
      "3,000-msg thread: first open after launch, first capture already matching the final screen",
    metric: "visual_thread_first_rows3000",
    field: "visualFirstMs",
    unit: "ms",
  },
  {
    section:
      "Visually complete (screen captures; START -> content band stable for good, and -> first capture matching it)",
    label: "3,000-msg thread: reopen (cached), visually complete",
    metric: "visual_thread_cached_rows3000",
    field: "visualMs",
    unit: "ms",
  },
  {
    section:
      "Visually complete (screen captures; START -> content band stable for good, and -> first capture matching it)",
    label: "3,000-msg thread: reopen (cached), first capture already matching the final screen",
    metric: "visual_thread_cached_rows3000",
    field: "visualFirstMs",
    unit: "ms",
  },
  {
    section:
      "Visually complete (screen captures; START -> content band stable for good, and -> first capture matching it)",
    label: "3,000-msg thread: reopen (cached), marker in the same runs",
    metric: "visual_thread_cached_rows3000",
    field: "markerMs",
    unit: "ms",
  },
  {
    section:
      "Visually complete (screen captures; START -> content band stable for good, and -> first capture matching it)",
    label: "20 KB markdown reply: first open after launch, visually complete",
    metric: "visual_thread_first_markdown",
    field: "visualMs",
    unit: "ms",
  },
  {
    section:
      "Visually complete (screen captures; START -> content band stable for good, and -> first capture matching it)",
    label:
      "20 KB markdown reply: first open after launch, first capture already matching the final screen",
    metric: "visual_thread_first_markdown",
    field: "visualFirstMs",
    unit: "ms",
  },
  {
    section:
      "Visually complete (screen captures; START -> content band stable for good, and -> first capture matching it)",
    label: "20 KB markdown reply: reopen (cached), visually complete",
    metric: "visual_thread_cached_markdown",
    field: "visualMs",
    unit: "ms",
  },
  {
    section:
      "Visually complete (screen captures; START -> content band stable for good, and -> first capture matching it)",
    label: "20 KB markdown reply: reopen (cached), first capture already matching the final screen",
    metric: "visual_thread_cached_markdown",
    field: "visualFirstMs",
    unit: "ms",
  },
  {
    section:
      "Visually complete (screen captures; START -> content band stable for good, and -> first capture matching it)",
    label: "20 KB markdown reply: reopen (cached), marker in the same runs",
    metric: "visual_thread_cached_markdown",
    field: "markerMs",
    unit: "ms",
  },
  {
    section:
      "Visually complete (screen captures; START -> content band stable for good, and -> first capture matching it)",
    label: "400-msg thread: link after process death, visually complete",
    metric: "visual_thread_killed_rows400",
    field: "visualMs",
    unit: "ms",
  },
  {
    section:
      "Visually complete (screen captures; START -> content band stable for good, and -> first capture matching it)",
    label:
      "400-msg thread: link after process death, first capture already matching the final screen",
    metric: "visual_thread_killed_rows400",
    field: "visualFirstMs",
    unit: "ms",
  },
  {
    section:
      "Visually complete (screen captures; START -> content band stable for good, and -> first capture matching it)",
    label: "400-msg thread: link after process death, marker in the same runs",
    metric: "visual_thread_killed_rows400",
    field: "markerMs",
    unit: "ms",
  },
  {
    section:
      "Visually complete (screen captures; START -> content band stable for good, and -> first capture matching it)",
    label: "20 KB markdown reply: link after process death, visually complete",
    metric: "visual_thread_killed_markdown",
    field: "visualMs",
    unit: "ms",
  },
  {
    section:
      "Visually complete (screen captures; START -> content band stable for good, and -> first capture matching it)",
    label:
      "20 KB markdown reply: link after process death, first capture already matching the final screen",
    metric: "visual_thread_killed_markdown",
    field: "visualFirstMs",
    unit: "ms",
  },
  {
    section:
      "Visually complete (screen captures; START -> content band stable for good, and -> first capture matching it)",
    label: "20 KB markdown reply: link after process death, marker in the same runs",
    metric: "visual_thread_killed_markdown",
    field: "markerMs",
    unit: "ms",
  },
  {
    section:
      "Visually complete (screen captures; START -> content band stable for good, and -> first capture matching it)",
    label: "capture interval (resolution), cold-start runs",
    metric: "visual_cold_home",
    field: "intervalMs",
    unit: "ms",
  },
  {
    section:
      "Visually complete (screen captures; START -> content band stable for good, and -> first capture matching it)",
    label: "capture interval (resolution), cached 400-msg runs",
    metric: "visual_thread_cached_rows400",
    field: "intervalMs",
    unit: "ms",
  },
  {
    section: "Memory",
    label: "PSS on Home after cold start",
    metric: "cold_start",
    field: "pssHomeKb",
    unit: "MB",
    transform: (kb) => kb / 1024,
  },
  {
    section: "Memory",
    label: "PSS after scroll test",
    metric: "pss_after_scroll",
    field: "kb",
    unit: "MB",
    transform: (kb) => kb / 1024,
  },
  {
    section: "Memory",
    label: "PSS after stream test",
    metric: "pss_after_stream",
    field: "kb",
    unit: "MB",
    transform: (kb) => kb / 1024,
  },
];

const fmt = (value: number | null, unit: string) =>
  value === null
    ? "—"
    : unit === "MB" || unit === "%" || unit === "fps"
      ? value.toFixed(1)
      : String(Math.round(value));

const json: Record<string, unknown> = { meta, apps: {} as Record<string, unknown> };
const lines: string[] = ["# Android perf lab results", ""];
if (Object.keys(meta).length > 0) {
  lines.push("```", JSON.stringify(meta, null, 2), "```", "");
}
lines.push(
  "Each cell: median / p90 / min–max (n). p90 is nearest-rank. Frame rows (gfxinfo and framestats) are per-repetition values (one value per scroll or stream run) aggregated across repetitions. `—` = not measured or no sample. `n` counts samples with a value; misses are listed under each table.",
  "",
);

let section = "";
const header = `| Metric | ${raws.map((raw) => raw.app).join(" | ")} |`;
const divider = `| --- | ${raws.map(() => "---").join(" | ")} |`;
const misses: string[] = [];
for (const row of rows) {
  if (row.section !== section) {
    if (misses.length > 0) lines.push("", ...misses.map((miss) => `- ${miss}`));
    misses.length = 0;
    section = row.section;
    lines.push("", `## ${section}`, "", header, divider);
  }
  const cells = raws.map((raw) => {
    const all = raw.samples[row.metric] ?? [];
    // A sample whose focused window was not the app (a system dialog on top) is listed, not used.
    const covered = all.filter((sample) => sample.focusApp === false).length;
    if (covered > 0)
      misses.push(
        `${raw.app}: ${row.label}: ${covered} of ${all.length} samples excluded (focused window was not the app: ${[...new Set(all.filter((sample) => sample.focusApp === false).map((sample) => String(sample.focus)))].join(", ")})`,
      );
    const values = all
      .filter((sample) => sample.focusApp !== false)
      .map((sample) => {
        const value = sample[row.field];
        return typeof value === "number" && row.transform ? row.transform(value) : value;
      });
    const result = stats(values);
    ((json.apps as Record<string, Record<string, unknown>>)[raw.app] ??= {})[
      `${row.metric}.${row.field}`
    ] = {
      ...result,
      unit: row.unit,
      values,
    };
    if (result.missing > 0)
      misses.push(
        `${raw.app}: ${row.label}: ${result.missing} of ${values.length} samples had no value`,
      );
    if (result.n === 0) return "—";
    return `${fmt(result.median, row.unit)} / ${fmt(result.p90, row.unit)} / ${fmt(result.min, row.unit)}–${fmt(result.max, row.unit)} (${result.n})`;
  });
  lines.push(`| ${row.label}${row.unit ? ` [${row.unit}]` : ""} | ${cells.join(" | ")} |`);
}
if (misses.length > 0) lines.push("", ...misses.map((miss) => `- ${miss}`));

// Every framestats frame of every repetition pooled, per scenario (frames.jsonl from bench.ts).
lines.push(
  "",
  "## Framestats pooled over all repetitions",
  "",
  "Per-frame times from `dumpsys gfxinfo framestats` (Flags = 0 frames only). total = IntendedVsync->FrameCompleted; UI = IntendedVsync->SyncQueued (main thread, including the wait for it); RT = SyncStart->SwapBuffers; deadline = FrameDeadline (or 16.7 ms).",
  "",
  "| App | Scenario | frames | past deadline % | UI > 16.7 ms % | total p50 / p90 / p99 [ms] | UI p50 / p90 / p99 [ms] | RT p50 / p90 [ms] |",
  "| --- | --- | --- | --- | --- | --- | --- | --- |",
);
const pooled: Record<string, unknown> = {};
for (const raw of raws) {
  const file = NodePath.join(dir, raw.app, "frames.jsonl");
  if (!NodeFS.existsSync(file)) continue;
  const byScenario = new Map<string, Array<Record<string, number | null>>>();
  for (const line of NodeFS.readFileSync(file, "utf8").split("\n")) {
    if (!line.trim()) continue;
    const entry = JSON.parse(line) as { label: string; rows: Array<Record<string, number | null>> };
    const scenario = entry.label.replace(/-\d+$/, "");
    byScenario.set(scenario, [...(byScenario.get(scenario) ?? []), ...entry.rows]);
  }
  for (const [scenario, frames] of byScenario) {
    const sorted = (key: string) =>
      frames.map((frame) => frame[key] as number).sort((a, b) => a - b);
    const q = (values: number[], p: number) =>
      values.length ? values[Math.min(values.length - 1, Math.ceil(p * values.length) - 1)]! : NaN;
    const total = sorted("totalMs");
    const ui = sorted("uiMs");
    const rt = sorted("renderMs");
    const late = frames.filter(
      (frame) => (frame.totalMs as number) > ((frame.deadlineMs as number | null) ?? 1000 / 60),
    ).length;
    const uiLate = frames.filter((frame) => (frame.uiMs as number) > 1000 / 60).length;
    const pctOf = (count: number) =>
      frames.length ? ((100 * count) / frames.length).toFixed(1) : "—";
    const f = (value: number) => (Number.isFinite(value) ? value.toFixed(1) : "—");
    pooled[`${raw.app}.${scenario}`] = {
      frames: frames.length,
      latePct: frames.length ? (100 * late) / frames.length : null,
      uiOver16Pct: frames.length ? (100 * uiLate) / frames.length : null,
      total: [q(total, 0.5), q(total, 0.9), q(total, 0.99)],
      ui: [q(ui, 0.5), q(ui, 0.9), q(ui, 0.99)],
      rt: [q(rt, 0.5), q(rt, 0.9)],
    };
    lines.push(
      `| ${raw.app} | ${scenario} | ${frames.length} | ${pctOf(late)} | ${pctOf(uiLate)} | ${f(q(total, 0.5))} / ${f(q(total, 0.9))} / ${f(q(total, 0.99))} | ${f(q(ui, 0.5))} / ${f(q(ui, 0.9))} / ${f(q(ui, 0.99))} | ${f(q(rt, 0.5))} / ${f(q(rt, 0.9))} |`,
    );
  }
}
json.framestatsPooled = pooled;

lines.push("", "## Other observations", "");
for (const raw of raws) {
  const resume = raw.samples.resume_after_kill ?? [];
  const reopened = resume.filter((sample) => sample.reopenedThread === true).length;
  const killed = resume.filter((sample) => sample.killed === true).length;
  const bg = raw.samples.resume_background_10s ?? [];
  const samePid = bg.filter((sample) => sample.samePid === true).length;
  const pauseTimeouts = [...bg, ...resume].filter(
    (sample) => sample.launcherPauseTimeout === true,
  ).length;
  lines.push(
    `- ${raw.app}: APK ${(raw.apkBytes / 1024 / 1024).toFixed(1)} MB; after am kill the launcher reopened the same thread ${reopened}/${resume.length} times (process confirmed dead ${killed}/${resume.length}); 10 s background resume kept the same process ${samePid}/${bg.length} times; launcher pause timeouts (up to 500 ms added by the system) in ${pauseTimeouts}/${bg.length + resume.length} resume samples.`,
  );
  for (const note of raw.notes ?? []) lines.push(`  - note: ${note}`);
}
const warm = raws.map(
  (raw) =>
    `${raw.app} warm-up cold start (excluded): ${JSON.stringify(raw.samples.warmup_cold_start ?? [])}`,
);
lines.push("", ...warm.map((line) => `- ${line}`));

NodeFS.writeFileSync(NodePath.join(dir, "results.md"), `${lines.join("\n")}\n`);
NodeFS.writeFileSync(NodePath.join(dir, "results.json"), JSON.stringify(json, null, 2));
console.log(lines.join("\n"));
