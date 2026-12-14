#!/usr/bin/env node
// oxlint-disable effecttsgo/node-builtin-import, effecttsgo/global-console -- host-side report over the benchmark's JSON files.
/**
 * Summarizes every chunk under --dir (round-N/<label>/samples.jsonl and meta.json) into
 * results.md: one row per case, one column per label, with median, p90, min-max and n, and every
 * failed run listed. A label ending in "-b" is the A/A repeat of its app.
 *
 *   node scripts/perf/report.ts --dir DIR [--out DIR/results.md]
 */
import * as NodeFS from "node:fs";
import * as NodePath from "node:path";

function arg(name: string, fallback?: string): string {
  const index = process.argv.indexOf(`--${name}`);
  const value = index >= 0 ? process.argv[index + 1] : undefined;
  if (value !== undefined) return value;
  if (fallback !== undefined) return fallback;
  throw new Error(`--${name} is required`);
}

const dir = NodePath.resolve(arg("dir"));
const outPath = NodePath.resolve(arg("out", NodePath.join(dir, "results.md")));

interface Sample {
  readonly label: string;
  readonly round: number;
  readonly case: string;
  readonly rep: number;
  readonly ok: boolean;
  readonly reason?: string;
  readonly visualCompleteMs?: number | null;
  readonly firstMatchMs?: number | null;
  readonly amTotalTimeMs?: number | null;
  readonly perFrame?: Record<string, number | null>;
  readonly aggregate?: Record<string, number | null>;
}

const samples: Sample[] = [];
const metas: Array<Record<string, any>> = [];
for (const roundDir of NodeFS.readdirSync(dir)
  .filter((name) => /^round-\d+$/.test(name))
  .sort()) {
  for (const label of NodeFS.readdirSync(NodePath.join(dir, roundDir))) {
    const chunk = NodePath.join(dir, roundDir, label);
    const file = NodePath.join(chunk, "samples.jsonl");
    if (NodeFS.existsSync(file))
      for (const line of NodeFS.readFileSync(file, "utf8").split("\n").filter(Boolean))
        samples.push(JSON.parse(line) as Sample);
    const meta = NodePath.join(chunk, "meta.json");
    if (NodeFS.existsSync(meta)) metas.push(JSON.parse(NodeFS.readFileSync(meta, "utf8")));
    else metas.push({ label, round: Number(roundDir.slice(6)), incomplete: true });
  }
}

const labels = [...new Set(samples.map((sample) => sample.label))].sort((a, b) =>
  a.replace(/-b$/, "~") < b.replace(/-b$/, "~") ? -1 : 1,
);
const primary = labels.filter((label) => !label.endsWith("-b"));

function stats(values: number[]) {
  const sorted = [...values].sort((a, b) => a - b);
  const at = (p: number) =>
    sorted[Math.min(sorted.length - 1, Math.ceil((p / 100) * sorted.length) - 1)]!;
  return sorted.length
    ? { median: at(50), p90: at(90), min: sorted[0]!, max: sorted.at(-1)!, n: sorted.length }
    : null;
}
const fmtMs = (value: number) =>
  value >= 1000 ? `${(value / 1000).toFixed(2)} s` : `${Math.round(value)} ms`;

const TIMED_CASES = [
  "cold_list",
  "cold_live",
  "open_first_short",
  "open_first_rows400",
  "open_first_rows3000",
  "open_cached_short",
  "open_cached_rows400",
  "open_cached_rows3000",
  "open_killed_short",
  "open_killed_rows400",
  "open_killed_rows3000",
];
const CASE_NAMES: Record<string, string> = {
  cold_list: "Cold start to cached thread list",
  cold_live: "Cold start to live data (thread created while app was dead)",
  open_first_short: "Open 4-msg thread, first open",
  open_first_rows400: "Open 400-msg thread, first open",
  open_first_rows3000: "Open 3,000-msg thread, first open",
  open_cached_short: "Open 4-msg thread, cached reopen",
  open_cached_rows400: "Open 400-msg thread, cached reopen",
  open_cached_rows3000: "Open 3,000-msg thread, cached reopen",
  open_killed_short: "Open 4-msg thread after process kill",
  open_killed_rows400: "Open 400-msg thread after process kill",
  open_killed_rows3000: "Open 3,000-msg thread after process kill",
};

const timed = (
  label: string,
  caseName: string,
  key: "visualCompleteMs" | "firstMatchMs" | "amTotalTimeMs",
) =>
  stats(
    samples
      .filter((sample) => sample.label === label && sample.case === caseName && sample.ok)
      .flatMap((sample) => (typeof sample[key] === "number" ? [sample[key] as number] : [])),
  );
const tried = (label: string, caseName: string) =>
  samples.filter((sample) => sample.label === label && sample.case === caseName).length;

const lines: string[] = [];
lines.push("# Android benchmark results", "");
lines.push(
  "Visual complete (VC): from the system's ActivityTaskManager START line for the harness's intent to the first screenrecord frame after which the screen no longer changes. Cells: median (p90, min-max, n ok/tried).",
  "",
);
lines.push(
  `| Case | ${primary.join(" | ")} |`,
  `| --- | ${primary.map(() => "---").join(" | ")} |`,
);
for (const caseName of TIMED_CASES) {
  const cells = primary.map((label) => {
    const value = timed(label, caseName, "visualCompleteMs");
    const attempts = tried(label, caseName);
    if (!value) return attempts ? `no ok runs (0/${attempts})` : "not run";
    return `**${fmtMs(value.median)}** (${fmtMs(value.p90)}, ${fmtMs(value.min)}-${fmtMs(value.max)}, ${value.n}/${attempts})`;
  });
  lines.push(`| ${CASE_NAMES[caseName]} | ${cells.join(" | ")} |`);
}

lines.push("", "## System launch time (am start -W TotalTime, first app frame, diagnostic)", "");
lines.push(
  `| Case | ${primary.join(" | ")} |`,
  `| --- | ${primary.map(() => "---").join(" | ")} |`,
);
for (const caseName of TIMED_CASES.filter(
  (name) => name.startsWith("cold") || name.includes("killed"),
)) {
  const cells = primary.map((label) => {
    const value = timed(label, caseName, "amTotalTimeMs");
    return value
      ? `${fmtMs(value.median)} (${fmtMs(value.min)}-${fmtMs(value.max)}, n=${value.n})`
      : "-";
  });
  lines.push(`| ${CASE_NAMES[caseName]} | ${cells.join(" | ")} |`);
}

lines.push("", "## Frames (gfxinfo framestats, per-frame rows, all rounds pooled)", "");
const frameCases = ["fling_3000", "stream_fling"];
lines.push(
  "| Case | App | frames | total p50/p90/p99 ms | UI thread p50/p90/p99 ms | RenderThread+GPU p50/p90/p99 ms | >8.3 ms | >16.7 ms | gfxinfo janky |",
  "| --- | --- | --- | --- | --- | --- | --- | --- | --- |",
);
const f1 = (value: number | null | undefined) =>
  typeof value === "number" ? value.toFixed(1) : "-";
for (const caseName of frameCases)
  for (const label of primary) {
    const runs = samples.filter((sample) => sample.label === label && sample.case === caseName);
    if (!runs.length) continue;
    const ok = runs.filter((run) => run.ok && run.perFrame);
    const sum = (key: string) =>
      ok.reduce((total, run) => total + Number(run.perFrame?.[key] ?? 0), 0);
    const mid = (key: string) =>
      stats(
        ok.flatMap((run) =>
          typeof run.perFrame?.[key] === "number" ? [run.perFrame[key] as number] : [],
        ),
      )?.median;
    const frames = sum("frames");
    const janky = ok.reduce((total, run) => total + Number(run.aggregate?.jankyFrames ?? 0), 0);
    const rendered = ok.reduce((total, run) => total + Number(run.aggregate?.totalFrames ?? 0), 0);
    lines.push(
      `| ${caseName} | ${label} | ${frames} (${ok.length}/${runs.length} runs) | ${f1(mid("totalP50"))}/${f1(mid("totalP90"))}/${f1(mid("totalP99"))} | ${f1(mid("uiP50"))}/${f1(mid("uiP90"))}/${f1(mid("uiP99"))} | ${f1(mid("gpuP50"))}/${f1(mid("gpuP90"))}/${f1(mid("gpuP99"))} | ${frames ? ((sum("over8_3ms") / frames) * 100).toFixed(1) : "-"}% | ${frames ? ((sum("over16_7ms") / frames) * 100).toFixed(1) : "-"}% | ${rendered ? ((janky / rendered) * 100).toFixed(1) : "-"}% of ${rendered} |`,
    );
  }

lines.push("", "## Memory (PSS, MB, median over rounds)", "");
lines.push(
  "| Point | " + primary.join(" | ") + " |",
  "| --- | " + primary.map(() => "---").join(" | ") + " |",
);
const mem = (label: string, pick: (meta: Record<string, any>) => number[]) =>
  stats(
    metas
      .filter((meta) => meta.label === label)
      .flatMap(pick)
      .filter((value) => typeof value === "number"),
  );
const memRows: Array<[string, (meta: Record<string, any>) => number[]]> = [
  ["Idle after cold start (+3 s)", (meta) => meta.pssIdleKb ?? []],
  [
    "After opening the 3,000-msg thread (+8 s)",
    (meta) => (meta.pssAfter3000Kb ? [meta.pssAfter3000Kb] : []),
  ],
  [
    "After streaming 20 KB while flinging",
    (meta) => (meta.pssAfterStreamKb ? [meta.pssAfterStreamKb] : []),
  ],
];
for (const [name, pick] of memRows)
  lines.push(
    `| ${name} | ${primary
      .map((label) => {
        const value = mem(label, pick);
        return value
          ? `${(value.median / 1024).toFixed(0)} (${(value.min / 1024).toFixed(0)}-${(value.max / 1024).toFixed(0)}, n=${value.n})`
          : "-";
      })
      .join(" | ")} |`,
  );

const aa = labels.filter((label) => label.endsWith("-b"));
if (aa.length) {
  lines.push("", "## A/A noise floor (same APK measured twice per round)", "");
  lines.push("| Case | App | A median | B median | B vs A |", "| --- | --- | --- | --- | --- |");
  for (const b of aa) {
    const a = b.slice(0, -2);
    for (const caseName of TIMED_CASES) {
      const va = timed(a, caseName, "visualCompleteMs");
      const vb = timed(b, caseName, "visualCompleteMs");
      if (!va || !vb) continue;
      lines.push(
        `| ${CASE_NAMES[caseName]} | ${a} | ${fmtMs(va.median)} | ${fmtMs(vb.median)} | ${(((vb.median - va.median) / va.median) * 100).toFixed(1)}% |`,
      );
    }
  }
}

lines.push("", "## Failed or missed runs (all listed, none dropped)", "");
const failed = samples.filter((sample) => !sample.ok);
if (!failed.length) lines.push("None.");
for (const sample of failed)
  lines.push(
    `- round ${sample.round} ${sample.label} ${sample.case} #${sample.rep}: ${sample.reason}`,
  );
const incomplete = metas.filter((meta) => meta.incomplete);
for (const meta of incomplete)
  lines.push(`- round ${meta.round} ${meta.label}: chunk did not finish (no meta.json)`);

lines.push("", "## Chunks", "");
for (const meta of metas.filter((meta) => !meta.incomplete))
  lines.push(
    `- round ${meta.round} ${meta.label}: ${meta.startedAt} to ${meta.finishedAt}; compile: ${meta.install?.compile} in ${meta.install?.compileMs} ms; pair check ${meta.pairCheck}; host ${meta.hostLoad}`,
  );

NodeFS.writeFileSync(outPath, `${lines.join("\n")}\n`);
NodeFS.writeFileSync(
  NodePath.join(NodePath.dirname(outPath), "samples-all.json"),
  JSON.stringify(samples),
);
console.log(lines.join("\n"));
