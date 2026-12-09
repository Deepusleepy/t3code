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
for (const name of ["mobile", "nitro", "mobile-variant", "compose", "compose-bounded", "compose-hermes"]) {
  const file = NodePath.join(dir, name, "raw.json");
  if (NodeFS.existsSync(file)) raws.push({ ...JSON.parse(NodeFS.readFileSync(file, "utf8")), app: name });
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
  const numbers = values.filter((value): value is number => typeof value === "number" && Number.isFinite(value));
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
  { section: "Startup", label: "Cold start TTID (am start -W TotalTime)", metric: "cold_start", field: "totalTime", unit: "ms" },
  { section: "Startup", label: "Cold start to Home rows (START -> home-rows marker)", metric: "cold_start", field: "homeContentMs", unit: "ms" },
  { section: "Startup", label: "Process start to Home rows", metric: "cold_start", field: "homeContentFromProcMs", unit: "ms" },
  ...THREADS.map(([key, label]) => ({ section: "Thread open (process alive)", label: `${label}: first open after launch`, metric: `thread_open_first_${key}`, field: "rowsMs", unit: "ms" })),
  ...THREADS.map(([key, label]) => ({ section: "Thread open (process alive)", label: `${label}: reopen (cached)`, metric: `thread_open_cached_${key}`, field: "rowsMs", unit: "ms" })),
  ...THREADS.map(([key, label]) => ({ section: "Thread open after process death", label: `${label}: link -> rows`, metric: `thread_open_killed_${key}`, field: "rowsMs", unit: "ms" })),
  ...THREADS.map(([key, label]) => ({ section: "Thread open after process death", label: `${label}: TTID`, metric: `thread_open_killed_${key}`, field: "totalTime", unit: "ms" })),
  { section: "Jank: scrolling 3,000-msg thread", label: "Janky frames", metric: "jank_scroll_rows3000", field: "jankyPercent", unit: "%" },
  { section: "Jank: scrolling 3,000-msg thread", label: "Frame time p50", metric: "jank_scroll_rows3000", field: "p50", unit: "ms" },
  { section: "Jank: scrolling 3,000-msg thread", label: "Frame time p90", metric: "jank_scroll_rows3000", field: "p90", unit: "ms" },
  { section: "Jank: scrolling 3,000-msg thread", label: "Frame time p99", metric: "jank_scroll_rows3000", field: "p99", unit: "ms" },
  { section: "Jank: scrolling 3,000-msg thread", label: "Frames rendered", metric: "jank_scroll_rows3000", field: "totalFrames", unit: "" },
  { section: "Jank: streaming 20 KB reply", label: "Janky frames", metric: "jank_stream", field: "jankyPercent", unit: "%" },
  { section: "Jank: streaming 20 KB reply", label: "Frame time p50", metric: "jank_stream", field: "p50", unit: "ms" },
  { section: "Jank: streaming 20 KB reply", label: "Frame time p90", metric: "jank_stream", field: "p90", unit: "ms" },
  { section: "Jank: streaming 20 KB reply", label: "Frame time p99", metric: "jank_stream", field: "p99", unit: "ms" },
  { section: "Jank: streaming 20 KB reply", label: "Frames rendered", metric: "jank_stream", field: "totalFrames", unit: "" },
  { section: "Jank: streaming 20 KB reply", label: "Stream wall time (server)", metric: "jank_stream", field: "streamMs", unit: "ms" },
  { section: "Resume", label: "After 10 s in background: launcher TotalTime", metric: "resume_background_10s", field: "totalTime", unit: "ms" },
  { section: "Resume", label: "After am kill: launcher TotalTime", metric: "resume_after_kill", field: "totalTime", unit: "ms" },
  { section: "Resume", label: "After am kill: START -> same thread's rows", metric: "resume_after_kill", field: "threadRowsMs", unit: "ms" },
  { section: "Resume", label: "After am kill: START -> Home rows", metric: "resume_after_kill", field: "homeRowsMs", unit: "ms" },
  { section: "Memory", label: "PSS on Home after cold start", metric: "cold_start", field: "pssHomeKb", unit: "MB", transform: (kb) => kb / 1024 },
  { section: "Memory", label: "PSS after scroll test", metric: "pss_after_scroll", field: "kb", unit: "MB", transform: (kb) => kb / 1024 },
  { section: "Memory", label: "PSS after stream test", metric: "pss_after_stream", field: "kb", unit: "MB", transform: (kb) => kb / 1024 },
  // perf-compose's headless-Hermes spike (compose-hermes only): one hermes-ready per process start, one
  // shell decode per process, one thread decode per thread subscription. Field paths may be dotted.
  { section: "Headless Hermes (compose-hermes)", label: "Bytecode bundle size", metric: "hermes_ready", field: "hbcBytes", unit: "MB", transform: (b) => b / 1024 / 1024 },
  { section: "Headless Hermes (compose-hermes)", label: "loadLibrary (hermesvm + jsi + spike)", metric: "hermes_ready", field: "loadLibMs", unit: "ms" },
  { section: "Headless Hermes (compose-hermes)", label: "Read bundle from APK assets", metric: "hermes_ready", field: "readMs", unit: "ms" },
  { section: "Headless Hermes (compose-hermes)", label: "Create runtime", metric: "hermes_ready", field: "createMs", unit: "ms" },
  { section: "Headless Hermes (compose-hermes)", label: "Evaluate bundle", metric: "hermes_ready", field: "evalMs", unit: "ms" },
  { section: "Headless Hermes (compose-hermes)", label: "Process start -> runtime ready", metric: "hermes_ready", field: "sinceProcessStartMs", unit: "ms" },
  { section: "Headless Hermes (compose-hermes)", label: "JS heap after init", metric: "hermes_ready", field: "heapBytes", unit: "MB", transform: (b) => b / 1024 / 1024 },
  { section: "Headless Hermes (compose-hermes)", label: "Shell snapshot (from disk each start, or socket on pairing): first decode call (JSON.parse + Schema decode)", metric: "hermes_shell_decoded", field: "callMs", unit: "ms" },
  { section: "Headless Hermes (compose-hermes)", label: "Shell snapshot: Schema decode part", metric: "hermes_shell_decoded", field: "result.decodeMs", unit: "ms" },
  { section: "Headless Hermes (compose-hermes)", label: "Shell snapshot: warm repeat call", metric: "hermes_shell_decoded", field: "warmCallMs", unit: "ms" },
  { section: "Headless Hermes (compose-hermes)", label: "Process start -> first decoded shell", metric: "hermes_shell_decoded", field: "sinceProcessStartMs", unit: "ms" },
  { section: "Headless Hermes (compose-hermes)", label: "Main-thread vsync gaps > 33 ms up to that point", metric: "hermes_shell_decoded", field: "mainFrames.over33ms", unit: "" },
  { section: "Headless Hermes (compose-hermes)", label: "Thread snapshot: first decode call", metric: "hermes_thread_decoded", field: "callMs", unit: "ms" },
  { section: "Headless Hermes (compose-hermes)", label: "Thread snapshot: warm repeat call", metric: "hermes_thread_decoded", field: "warmCallMs", unit: "ms" },
  { section: "Headless Hermes (compose-hermes)", label: "Thread snapshot: rows decoded", metric: "hermes_thread_decoded", field: "result.rows", unit: "" },
];

/** Reads `a.b.c` from a sample. */
const pick = (sample: Sample, path: string): unknown =>
  path.split(".").reduce<unknown>((value, key) => (value && typeof value === "object" ? (value as Sample)[key] : undefined), sample);

const fmt = (value: number | null, unit: string) =>
  value === null ? "—" : unit === "MB" || unit === "%" ? value.toFixed(1) : String(Math.round(value));

const json: Record<string, unknown> = { meta, apps: {} as Record<string, unknown> };
const lines: string[] = ["# Android perf lab results", ""];
if (Object.keys(meta).length > 0) {
  lines.push("```", JSON.stringify(meta, null, 2), "```", "");
}
lines.push(
  "Each cell: median / p90 / min–max (n). p90 is nearest-rank. `—` = not measured or no sample. `n` counts samples with a value; misses are listed under each table.",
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
    const values = (raw.samples[row.metric] ?? []).map((sample) => {
      const value = pick(sample, row.field);
      return typeof value === "number" && row.transform ? row.transform(value) : value;
    });
    const result = stats(values);
    ((json.apps as Record<string, Record<string, unknown>>)[raw.app] ??= {})[`${row.metric}.${row.field}`] = {
      ...result,
      unit: row.unit,
      values,
    };
    if (result.missing > 0) misses.push(`${raw.app}: ${row.label}: ${result.missing} of ${values.length} samples had no value`);
    if (result.n === 0) return "—";
    return `${fmt(result.median, row.unit)} / ${fmt(result.p90, row.unit)} / ${fmt(result.min, row.unit)}–${fmt(result.max, row.unit)} (${result.n})`;
  });
  lines.push(`| ${row.label}${row.unit ? ` [${row.unit}]` : ""} | ${cells.join(" | ")} |`);
}
if (misses.length > 0) lines.push("", ...misses.map((miss) => `- ${miss}`));

// Thread-snapshot decodes mix 4-row and 3,000-row frames, so also split them by rows decoded.
for (const raw of raws) {
  const decoded = raw.samples.hermes_thread_decoded ?? [];
  if (decoded.length === 0) continue;
  const byRows = new Map<number, Sample[]>();
  for (const sample of decoded) {
    const rowCount = Number(pick(sample, "result.rows"));
    (byRows.get(rowCount) ?? byRows.set(rowCount, []).get(rowCount)!).push(sample);
  }
  lines.push("", `## Headless Hermes thread-snapshot decode by size (${raw.app})`, "", "| Rows | Frame KB | first call ms | Schema decode ms | warm call ms | JS heap MB |", "| --- | --- | --- | --- | --- | --- |");
  const cell = (samples: Sample[], path: string, scale = 1) => {
    const result = stats(samples.map((sample) => { const value = pick(sample, path); return typeof value === "number" ? value / scale : value; }));
    return result.n === 0 ? "—" : `${fmt(result.median, "MB")} / ${fmt(result.p90, "MB")} / ${fmt(result.min, "MB")}–${fmt(result.max, "MB")} (${result.n})`;
  };
  for (const [rowCount, samples] of [...byRows.entries()].sort((a, b) => a[0] - b[0])) {
    lines.push(`| ${rowCount} | ${cell(samples, "result.bytes", 1024)} | ${cell(samples, "callMs")} | ${cell(samples, "result.decodeMs")} | ${cell(samples, "warmCallMs")} | ${cell(samples, "heapBytes", 1024 * 1024)} |`);
  }
}

lines.push("", "## Other observations", "");
for (const raw of raws) {
  const resume = raw.samples.resume_after_kill ?? [];
  const reopened = resume.filter((sample) => sample.reopenedThread === true).length;
  const killed = resume.filter((sample) => sample.killed === true).length;
  const bg = raw.samples.resume_background_10s ?? [];
  const samePid = bg.filter((sample) => sample.samePid === true).length;
  lines.push(
    `- ${raw.app}: APK ${(raw.apkBytes / 1024 / 1024).toFixed(1)} MB; after am kill the launcher reopened the same thread ${reopened}/${resume.length} times (process confirmed dead ${killed}/${resume.length}); 10 s background resume kept the same process ${samePid}/${bg.length} times.`,
  );
  for (const note of raw.notes ?? []) lines.push(`  - note: ${note}`);
}
const warm = raws.map((raw) => `${raw.app} warm-up cold start (excluded): ${JSON.stringify(raw.samples.warmup_cold_start ?? [])}`);
lines.push("", ...warm.map((line) => `- ${line}`));

NodeFS.writeFileSync(NodePath.join(dir, "results.md"), `${lines.join("\n")}\n`);
NodeFS.writeFileSync(NodePath.join(dir, "results.json"), JSON.stringify(json, null, 2));
console.log(lines.join("\n"));
