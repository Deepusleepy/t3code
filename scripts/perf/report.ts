#!/usr/bin/env node
// oxlint-disable effecttsgo/node-builtin-import, effecttsgo/global-console -- host-side report over the benchmark's JSON files.
/**
 * Summarizes benchmark chunks into results.md and, for A/B runs, prints the unit 8 gate (rows 8-12).
 *   node scripts/perf/report.ts --dir DIR [--out DIR/results.md] [--base B --candidate C] [--target phone|emulator]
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

export interface Sample {
  readonly label: string;
  readonly round: number;
  readonly case: string;
  readonly rep: number;
  readonly ok: boolean;
  readonly reason?: string;
  readonly visualCompleteMs?: number | null;
  readonly firstMatchMs?: number | null;
  readonly firstChangeMs?: number | null;
  readonly amTotalTimeMs?: number | null;
  readonly reportFullyDrawnMs?: number | null;
  readonly reportFullyDrawnFromStartMs?: number | null;
  readonly touchToSubscribeWireMs?: number | null;
  readonly openToSubscribeWireMs?: number | null;
  readonly appTouchToSubscribeMs?: number | null;
  readonly appStalePaintMs?: number | null;
  readonly appCurrentMs?: number | null;
  readonly appStaleToCurrentMs?: number | null;
  readonly subscribeResume?: boolean;
  readonly perFrame?: Record<string, number | null>;
  readonly aggregate?: Record<string, number | null>;
}

export interface GateRowResult {
  readonly row: string;
  readonly metric: string;
  readonly unit: "ms" | "MB" | "%";
  readonly baseRounds: ReadonlyArray<number>;
  readonly candRounds: ReadonlyArray<number>;
  readonly baseMedian: number | null;
  readonly candMedian: number | null;
  readonly spread: number | null;
  readonly allowed: number | null;
  readonly absCap: number | null;
  readonly status: "PASS" | "FAIL" | "MISSING";
  readonly detail?: string | undefined;
}

export function stats(values: ReadonlyArray<number>) {
  const sorted = [...values].sort((a, b) => a - b);
  const at = (p: number) =>
    sorted[Math.min(sorted.length - 1, Math.ceil((p / 100) * sorted.length) - 1)]!;
  return sorted.length
    ? { median: at(50), p90: at(90), min: sorted[0]!, max: sorted.at(-1)!, n: sorted.length }
    : null;
}

export function medianOf(values: ReadonlyArray<number>): number | null {
  if (!values.length) return null;
  const sorted = [...values].sort((a, b) => a - b);
  const mid = Math.floor(sorted.length / 2);
  return sorted.length % 2 === 1 ? sorted[mid]! : (sorted[mid - 1]! + sorted[mid]!) / 2;
}

export function evaluateContinuousGate(params: {
  readonly row: string;
  readonly metric: string;
  readonly unit: "ms" | "MB";
  readonly baseRounds: ReadonlyArray<number>;
  readonly candRounds: ReadonlyArray<number>;
  readonly absCap?: number | undefined;
  readonly absFloor?: number | undefined;
  readonly detail?: string | undefined;
}): GateRowResult {
  const baseMedian = medianOf(params.baseRounds);
  const candMedian = medianOf(params.candRounds);
  const absCap = params.absCap ?? null;
  if (baseMedian === null || candMedian === null) {
    return {
      row: params.row,
      metric: params.metric,
      unit: params.unit,
      baseRounds: params.baseRounds,
      candRounds: params.candRounds,
      baseMedian,
      candMedian,
      spread: null,
      allowed: null,
      absCap,
      status: "MISSING",
      detail: params.detail,
    };
  }
  const spread = Math.max(...params.baseRounds) - Math.min(...params.baseRounds);
  const defaultFloor = params.unit === "ms" ? 2.0 : 0.5;
  const floor = params.absFloor ?? defaultFloor;
  const allowed = baseMedian + Math.max(0.05 * baseMedian, 2 * spread, floor);
  const relPass = candMedian <= allowed;
  const absPass = absCap === null || candMedian <= absCap;
  return {
    row: params.row,
    metric: params.metric,
    unit: params.unit,
    baseRounds: params.baseRounds,
    candRounds: params.candRounds,
    baseMedian,
    candMedian,
    spread,
    allowed,
    absCap,
    status: relPass && absPass ? "PASS" : "FAIL",
    detail: params.detail,
  };
}

export function evaluatePercentGate(params: {
  readonly row: string;
  readonly metric: string;
  readonly baseRounds: ReadonlyArray<number>;
  readonly candRounds: ReadonlyArray<number>;
  readonly detail?: string | undefined;
}): GateRowResult {
  const baseMedian = medianOf(params.baseRounds);
  const candMedian = medianOf(params.candRounds);
  if (baseMedian === null || candMedian === null) {
    return {
      row: params.row,
      metric: params.metric,
      unit: "%",
      baseRounds: params.baseRounds,
      candRounds: params.candRounds,
      baseMedian,
      candMedian,
      spread: null,
      allowed: null,
      absCap: null,
      status: "MISSING",
      detail: params.detail,
    };
  }
  const spread = Math.max(...params.baseRounds) - Math.min(...params.baseRounds);
  const allowed = baseMedian + Math.max(0.5, 2 * spread);
  return {
    row: params.row,
    metric: params.metric,
    unit: "%",
    baseRounds: params.baseRounds,
    candRounds: params.candRounds,
    baseMedian,
    candMedian,
    spread,
    allowed,
    absCap: null,
    status: candMedian <= allowed ? "PASS" : "FAIL",
    detail: params.detail,
  };
}

const fmtMs = (value: number) =>
  value >= 1000 ? `${(value / 1000).toFixed(2)} s` : `${Math.round(value)} ms`;

const fmtGateVal = (value: number | null, unit: "ms" | "MB" | "%") => {
  if (value === null) return "-";
  if (unit === "ms") return `${Math.round(value)} ms`;
  if (unit === "MB") return `${value.toFixed(1)} MB`;
  return `${value.toFixed(2)}%`;
};

const fmtRounds = (values: ReadonlyArray<number>, unit: "ms" | "MB" | "%") => {
  if (!values.length) return "-";
  return values
    .map((v) => (unit === "ms" ? `${Math.round(v)}` : unit === "MB" ? v.toFixed(1) : v.toFixed(2)))
    .join("/");
};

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
  "reopen_stale_rows3000",
  "touch_open_short",
  "touch_open_rows3000",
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
  reopen_stale_rows3000: "Reopen stale 3,000-msg thread to current",
  touch_open_short: "Tap 4-msg thread on connected Home",
  touch_open_rows3000: "Tap 3,000-msg thread on connected Home",
};

type TimedField =
  | "visualCompleteMs"
  | "firstMatchMs"
  | "amTotalTimeMs"
  | "reportFullyDrawnMs"
  | "reportFullyDrawnFromStartMs"
  | "touchToSubscribeWireMs"
  | "openToSubscribeWireMs"
  | "appTouchToSubscribeMs"
  | "appStalePaintMs"
  | "appCurrentMs"
  | "appStaleToCurrentMs";

function roundMediansForCase(
  samples: ReadonlyArray<Sample>,
  label: string,
  caseName: string,
  key: TimedField,
): number[] {
  const byRound = new Map<number, number[]>();
  for (const sample of samples) {
    if (sample.label !== label || sample.case !== caseName || !sample.ok) continue;
    const value = sample[key];
    if (typeof value !== "number" || !Number.isFinite(value)) continue;
    const list = byRound.get(sample.round) ?? [];
    list.push(value);
    byRound.set(sample.round, list);
  }
  return [...byRound.entries()]
    .sort((a, b) => a[0] - b[0])
    .flatMap(([, values]) => {
      const m = medianOf(values);
      return m === null ? [] : [m];
    });
}

function roundFramePcts(
  samples: ReadonlyArray<Sample>,
  label: string,
  caseName: string,
  field: "over8_3ms" | "over16_7ms",
): { rounds: number[]; totalFrames: number; totalOver: number } {
  const byRound = new Map<number, { over: number; frames: number }>();
  let totalFrames = 0;
  let totalOver = 0;
  for (const sample of samples) {
    if (sample.label !== label || sample.case !== caseName || !sample.ok || !sample.perFrame)
      continue;
    const frames = Number(sample.perFrame.frames ?? 0);
    const over = Number(sample.perFrame[field] ?? 0);
    if (!(frames > 0)) continue;
    totalFrames += frames;
    totalOver += over;
    const prev = byRound.get(sample.round) ?? { over: 0, frames: 0 };
    byRound.set(sample.round, { over: prev.over + over, frames: prev.frames + frames });
  }
  const rounds = [...byRound.entries()]
    .sort((a, b) => a[0] - b[0])
    .map(([, agg]) => (agg.over / agg.frames) * 100);
  return { rounds, totalFrames, totalOver };
}

function roundPssMb(
  metas: ReadonlyArray<Record<string, any>>,
  label: string,
  pickKb: (meta: Record<string, any>) => number[],
): { rounds: number[]; peakMb: number | null } {
  const byRound = new Map<number, number[]>();
  const allMb: number[] = [];
  for (const meta of metas) {
    if (meta.label !== label || meta.incomplete) continue;
    const kbs = pickKb(meta).filter((v) => typeof v === "number" && Number.isFinite(v));
    if (!kbs.length) continue;
    const mbs = kbs.map((kb) => kb / 1024);
    allMb.push(...mbs);
    const list = byRound.get(meta.round) ?? [];
    list.push(...mbs);
    byRound.set(meta.round, list);
  }
  const rounds = [...byRound.entries()]
    .sort((a, b) => a[0] - b[0])
    .flatMap(([, values]) => {
      const m = medianOf(values);
      return m === null ? [] : [m];
    });
  return { rounds, peakMb: allMb.length ? Math.max(...allMb) : null };
}

export function buildGateResults(params: {
  readonly samples: ReadonlyArray<Sample>;
  readonly metas: ReadonlyArray<Record<string, any>>;
  readonly baseLabel: string;
  readonly candLabel: string;
  readonly target: "phone" | "emulator";
}): GateRowResult[] {
  const { samples, metas, baseLabel, candLabel, target } = params;
  const rows: GateRowResult[] = [];
  const timeGate = (
    row: string,
    metric: string,
    caseName: string,
    field: TimedField,
    absCap?: number,
  ) =>
    rows.push(
      evaluateContinuousGate({
        row,
        metric,
        unit: "ms",
        baseRounds: roundMediansForCase(samples, baseLabel, caseName, field),
        candRounds: roundMediansForCase(samples, candLabel, caseName, field),
        absCap: target === "phone" ? absCap : undefined,
      }),
    );

  const row8 = target === "phone" ? "8" : "12 (8)";
  const row9 = target === "phone" ? "9" : "12 (9)";

  timeGate(row8, "Cold start to cached list (VC)", "cold_list", "visualCompleteMs");
  timeGate(row8, "Cold start to live data (VC)", "cold_live", "visualCompleteMs");
  timeGate(row8, "Open 4-msg thread, first (VC)", "open_first_short", "visualCompleteMs");
  timeGate(row8, "Open 400-msg thread, first (VC)", "open_first_rows400", "visualCompleteMs");
  timeGate(row8, "Open 3,000-msg thread, first (VC)", "open_first_rows3000", "visualCompleteMs");
  timeGate(row8, "Reopen 4-msg thread, cached (VC)", "open_cached_short", "visualCompleteMs", 40);
  timeGate(
    row8,
    "Reopen 400-msg thread, cached (VC)",
    "open_cached_rows400",
    "visualCompleteMs",
    40,
  );
  timeGate(
    row8,
    "Reopen 3,000-msg thread, cached (VC)",
    "open_cached_rows3000",
    "visualCompleteMs",
    40,
  );
  timeGate(row8, "Deep link 4-msg after kill (VC)", "open_killed_short", "visualCompleteMs");
  timeGate(row8, "Deep link 400-msg after kill (VC)", "open_killed_rows400", "visualCompleteMs");
  timeGate(row8, "Deep link 3,000-msg after kill (VC)", "open_killed_rows3000", "visualCompleteMs");
  timeGate(
    row8,
    "Stale 3,000-msg reopen to current (VC)",
    "reopen_stale_rows3000",
    "visualCompleteMs",
    280,
  );
  timeGate(
    row8,
    "Connected tap 4-msg to subscribeThread (wire)",
    "touch_open_short",
    "touchToSubscribeWireMs",
  );
  timeGate(
    row8,
    "Connected tap 3,000-msg to subscribeThread (wire)",
    "touch_open_rows3000",
    "touchToSubscribeWireMs",
  );
  timeGate(row8, "Connected tap 4-msg (VC)", "touch_open_short", "visualCompleteMs");
  timeGate(row8, "Connected tap 3,000-msg (VC)", "touch_open_rows3000", "visualCompleteMs");

  timeGate(row9, "Cold start amTotalTimeMs", "cold_list", "amTotalTimeMs", 165);
  timeGate(row9, "Cold start reportFullyDrawn", "cold_list", "reportFullyDrawnMs", 200);
  timeGate(row9, "Cold start visualComplete", "cold_list", "visualCompleteMs", 350);

  if (target === "phone") {
    const pssStates: Array<{
      metric: string;
      cap: number;
      pick: (meta: Record<string, any>) => number[];
    }> = [
      { metric: "PSS idle after cold start", cap: 48, pick: (m) => m.pssIdleKb ?? [] },
      {
        metric: "PSS 3,000-msg thread open",
        cap: 60,
        pick: (m) =>
          Array.isArray(m.pss3000OpenKb) && m.pss3000OpenKb.length
            ? m.pss3000OpenKb
            : m.pssAfter3000Kb
              ? [m.pssAfter3000Kb]
              : typeof m.pss3000Kb === "number"
                ? [m.pss3000Kb]
                : [],
      },
      {
        metric: "PSS streaming 20 KB while flinging",
        cap: 70,
        pick: (m) =>
          Array.isArray(m.pssDuringStreamKb) && m.pssDuringStreamKb.length
            ? m.pssDuringStreamKb
            : [],
      },
    ];
    for (const state of pssStates) {
      const basePss = roundPssMb(metas, baseLabel, state.pick);
      const candPss = roundPssMb(metas, candLabel, state.pick);
      const peakDetail =
        basePss.peakMb !== null && candPss.peakMb !== null
          ? `peak ${basePss.peakMb.toFixed(1)} vs ${candPss.peakMb.toFixed(1)} MB`
          : undefined;
      rows.push(
        evaluateContinuousGate({
          row: "10",
          metric: state.metric,
          unit: "MB",
          baseRounds: basePss.rounds,
          candRounds: candPss.rounds,
          absCap: state.cap,
          detail: peakDetail,
        }),
      );
    }

    const frameCases: Array<{ key: string; name: string }> = [
      { key: "fling_3000", name: "Fling 3,000-msg thread" },
      { key: "stream_fling", name: "Stream 20 KB while flinging" },
      { key: "fling_long", name: "Fling 5-20 KB replies" },
    ];
    for (const fc of frameCases) {
      for (const [field, label] of [
        ["over8_3ms", ">8.3 ms"],
        ["over16_7ms", ">16.7 ms"],
      ] as const) {
        const baseF = roundFramePcts(samples, baseLabel, fc.key, field);
        const candF = roundFramePcts(samples, candLabel, fc.key, field);
        rows.push(
          evaluatePercentGate({
            row: "11",
            metric: `${fc.name} (${label})`,
            baseRounds: baseF.rounds,
            candRounds: candF.rounds,
            detail:
              baseF.totalFrames && candF.totalFrames
                ? `${baseF.totalOver}/${baseF.totalFrames} vs ${candF.totalOver}/${candF.totalFrames} frames`
                : undefined,
          }),
        );
      }
    }
  }

  return rows;
}

export function generateReport(params: {
  readonly dir: string;
  readonly outPath: string;
  readonly baseLabel?: string | undefined;
  readonly candLabel?: string | undefined;
  readonly target?: "phone" | "emulator" | "auto" | undefined;
}) {
  const { dir, outPath } = params;
  const samples: Sample[] = [];
  const metas: Array<Record<string, any>> = [];
  for (const roundDir of NodeFS.readdirSync(dir)
    .filter((name) => /^round-\d+$/.test(name))
    .sort((a, b) => Number(a.slice(6)) - Number(b.slice(6)))) {
    for (const label of NodeFS.readdirSync(NodePath.join(dir, roundDir))) {
      const chunk = NodePath.join(dir, roundDir, label);
      if (!NodeFS.statSync(chunk).isDirectory()) continue;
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

  const baseLabel =
    params.baseLabel ||
    (labels.includes("native-base") && labels.includes("native-candidate")
      ? "native-base"
      : undefined);
  const candLabel =
    params.candLabel ||
    (labels.includes("native-base") && labels.includes("native-candidate")
      ? "native-candidate"
      : undefined);

  const detectedTarget: "phone" | "emulator" = (() => {
    if (params.target === "phone" || params.target === "emulator") return params.target;
    const model = String(metas.find((m) => m.device?.model)?.device?.model ?? "");
    return /sdk_gphone|emulator/i.test(model) ? "emulator" : "phone";
  })();

  const timed = (label: string, caseName: string, key: TimedField) =>
    stats(
      samples
        .filter((sample) => sample.label === label && sample.case === caseName && sample.ok)
        .flatMap((sample) => (typeof sample[key] === "number" ? [sample[key] as number] : [])),
    );
  const tried = (label: string, caseName: string) =>
    samples.filter((sample) => sample.label === label && sample.case === caseName).length;

  const lines: string[] = [];
  lines.push("# Android benchmark results", "");

  let gateSummary: {
    target: "phone" | "emulator";
    baseLabel: string;
    candLabel: string;
    passed: number;
    failed: number;
    missing: number;
    verified120Hz: boolean | null;
    rows: GateRowResult[];
  } | null = null;

  if (baseLabel && candLabel) {
    const gateRows = buildGateResults({
      samples,
      metas,
      baseLabel,
      candLabel,
      target: detectedTarget,
    });
    const passed = gateRows.filter((r) => r.status === "PASS").length;
    const failed = gateRows.filter((r) => r.status === "FAIL").length;
    const missing = gateRows.filter((r) => r.status === "MISSING").length;
    const hzFlags = metas
      .filter((m) => !m.incomplete && typeof m.verified120Hz === "boolean")
      .map((m) => Boolean(m.verified120Hz));
    const verified120Hz = hzFlags.length ? hzFlags.every(Boolean) : null;
    const roundsObserved = Math.max(
      0,
      ...metas.filter((m) => !m.incomplete).map((m) => Number(m.round ?? 0)),
    );

    gateSummary = {
      target: detectedTarget,
      baseLabel,
      candLabel,
      passed,
      failed,
      missing,
      verified120Hz,
      rows: gateRows,
    };

    lines.push(
      `## Cutover gate (${detectedTarget === "phone" ? "Rows 8 to 11, phone" : "Row 12, emulator AVD"}: ${baseLabel} vs ${candLabel})`,
      "",
    );
    lines.push(
      `Verdict: **${failed === 0 && missing === 0 ? "PASS" : "FAIL"}** (${passed} pass, ${failed} fail, ${missing} missing; rounds=${roundsObserved}${detectedTarget === "phone" ? `; 120 Hz verified=${String(verified120Hz)}` : ""}).`,
      "",
    );
    if (roundsObserved < 3) {
      lines.push(
        `> WARNING: Only ${roundsObserved} round(s) found. The design gate requires at least 3 alternating rounds per side.`,
        "",
      );
    }
    if (detectedTarget === "phone" && verified120Hz === false) {
      lines.push(
        `> WARNING: Display refresh rate was NOT verified at 120 Hz on at least one chunk. Row 11 (>8.3 ms) results are invalid until 120 Hz is confirmed.`,
        "",
      );
    }
    lines.push(
      "Rules: time/PSS passes when `cand <= base + max(5% of base, 2 * spread, floor)` (floor 2 ms / 0.5 MB, plus `<= abs cap` where set); frame-miss % passes when `cand <= base + max(0.5 pp, 2 * spread)`. Spread is `max - min` across baseline round medians.",
      "",
    );
    lines.push(
      "| Row | Metric | Base (r1/r2/r3) | Cand (r1/r2/r3) | Spread | Allowed | Abs cap | Status | Notes |",
      "| --- | --- | --- | --- | --- | --- | --- | --- | --- |",
    );
    for (const r of gateRows) {
      const baseCell = `${fmtGateVal(r.baseMedian, r.unit)} (${fmtRounds(r.baseRounds, r.unit)})`;
      const candCell = `${fmtGateVal(r.candMedian, r.unit)} (${fmtRounds(r.candRounds, r.unit)})`;
      const spreadCell =
        r.spread === null
          ? "-"
          : r.unit === "ms"
            ? `${Math.round(r.spread)} ms`
            : r.unit === "MB"
              ? `${r.spread.toFixed(1)} MB`
              : `${r.spread.toFixed(2)} pp`;
      const allowedCell = fmtGateVal(r.allowed, r.unit);
      const capCell = r.absCap !== null ? `<= ${fmtGateVal(r.absCap, r.unit)}` : "-";
      lines.push(
        `| ${r.row} | ${r.metric} | ${baseCell} | ${candCell} | ${spreadCell} | ${allowedCell} | ${capCell} | **${r.status}** | ${r.detail ?? ""} |`,
      );
    }
    lines.push("");
  }

  lines.push(
    "Visual complete (VC): from the system's ActivityTaskManager START line (or perfmark touch_down for tap cases) to the first screenrecord/scrcpy frame after which the screen no longer changes. Cells: median (p90, min-max, n ok/tried).",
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
    lines.push(`| ${CASE_NAMES[caseName] ?? caseName} | ${cells.join(" | ")} |`);
  }

  lines.push(
    "",
    "## Launch and endpoint timings (amTotalTime, reportFullyDrawn, wire subscribe)",
    "",
  );
  lines.push(
    `| Metric | ${primary.join(" | ")} |`,
    `| --- | ${primary.map(() => "---").join(" | ")} |`,
  );
  const diagRows: Array<[string, string, TimedField]> = [
    ["Cold list: am start -W TotalTime", "cold_list", "amTotalTimeMs"],
    ["Cold list: reportFullyDrawn (system)", "cold_list", "reportFullyDrawnMs"],
    ["Cold list: reportFullyDrawn (from START)", "cold_list", "reportFullyDrawnFromStartMs"],
    ["Cold live: am start -W TotalTime", "cold_live", "amTotalTimeMs"],
    ["Cold live: reportFullyDrawn (system)", "cold_live", "reportFullyDrawnMs"],
    ["Killed 3,000-msg: am start -W TotalTime", "open_killed_rows3000", "amTotalTimeMs"],
    ["Killed 3,000-msg: reportFullyDrawn", "open_killed_rows3000", "reportFullyDrawnMs"],
    ["Connected tap 4-msg -> subscribeThread (wire)", "touch_open_short", "touchToSubscribeWireMs"],
    [
      "Connected tap 4-msg -> subscribeThread (app T3Perf)",
      "touch_open_short",
      "appTouchToSubscribeMs",
    ],
    [
      "Connected tap 3,000-msg -> subscribeThread (wire)",
      "touch_open_rows3000",
      "touchToSubscribeWireMs",
    ],
    [
      "Connected tap 3,000-msg -> subscribeThread (app T3Perf)",
      "touch_open_rows3000",
      "appTouchToSubscribeMs",
    ],
    [
      "Stale 3,000-msg reopen -> subscribeThread (wire)",
      "reopen_stale_rows3000",
      "openToSubscribeWireMs",
    ],
    [
      "Stale 3,000-msg reopen -> stale paint (app T3Perf)",
      "reopen_stale_rows3000",
      "appStalePaintMs",
    ],
    ["Stale 3,000-msg reopen -> current (app T3Perf)", "reopen_stale_rows3000", "appCurrentMs"],
    [
      "Stale 3,000-msg stale-to-current delta (app T3Perf)",
      "reopen_stale_rows3000",
      "appStaleToCurrentMs",
    ],
  ];
  for (const [title, caseName, field] of diagRows) {
    const cells = primary.map((label) => {
      const value = timed(label, caseName, field);
      return value
        ? `${fmtMs(value.median)} (${fmtMs(value.min)}-${fmtMs(value.max)}, n=${value.n})`
        : "-";
    });
    if (cells.some((c) => c !== "-")) lines.push(`| ${title} | ${cells.join(" | ")} |`);
  }

  lines.push("", "## Frames (gfxinfo framestats, per-frame rows, all rounds pooled)", "");
  const frameCases = ["fling_3000", "stream_fling", "fling_long"];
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
      const rendered = ok.reduce(
        (total, run) => total + Number(run.aggregate?.totalFrames ?? 0),
        0,
      );
      lines.push(
        `| ${caseName} | ${label} | ${frames} (${ok.length}/${runs.length} runs) | ${f1(mid("totalP50"))}/${f1(mid("totalP90"))}/${f1(mid("totalP99"))} | ${f1(mid("uiP50"))}/${f1(mid("uiP90"))}/${f1(mid("uiP99"))} | ${f1(mid("gpuP50"))}/${f1(mid("gpuP90"))}/${f1(mid("gpuP99"))} | ${frames ? ((sum("over8_3ms") / frames) * 100).toFixed(1) : "-"}% | ${frames ? ((sum("over16_7ms") / frames) * 100).toFixed(1) : "-"}% | ${rendered ? ((janky / rendered) * 100).toFixed(1) : "-"}% of ${rendered} |`,
      );
    }

  lines.push("", "## Memory (PSS, MB, median over samples)", "");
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
      "3,000-msg thread open (+4/6/8 s or after kill)",
      (meta) =>
        Array.isArray(meta.pss3000OpenKb) && meta.pss3000OpenKb.length
          ? meta.pss3000OpenKb
          : meta.pssAfter3000Kb
            ? [meta.pssAfter3000Kb]
            : typeof meta.pss3000Kb === "number"
              ? [meta.pss3000Kb]
              : [],
    ],
    [
      "During streaming 20 KB while flinging",
      (meta) => (Array.isArray(meta.pssDuringStreamKb) ? meta.pssDuringStreamKb : []),
    ],
    [
      "After streaming 20 KB (+1.5 s, diagnostic)",
      (meta) => (meta.pssAfterStreamKb ? [meta.pssAfterStreamKb] : []),
    ],
  ];
  for (const [name, pick] of memRows)
    lines.push(
      `| ${name} | ${primary
        .map((label) => {
          const value = mem(label, pick);
          return value
            ? `${(value.median / 1024).toFixed(1)} (${(value.min / 1024).toFixed(1)}-${(value.max / 1024).toFixed(1)}, n=${value.n})`
            : "-";
        })
        .join(" | ")} |`,
    );

  const detailField = (
    label: string,
    pickDetails: (meta: Record<string, any>) => Array<Record<string, any>>,
    field: string,
  ) =>
    stats(
      metas
        .filter((meta) => meta.label === label && !meta.incomplete)
        .flatMap(pickDetails)
        .flatMap((d) => (typeof d?.[field] === "number" ? [d[field] as number] : [])),
    );
  const hasIdleDetail = primary.some(
    (label) =>
      detailField(
        label,
        (m) => (Array.isArray(m.pssIdleDetail) ? m.pssIdleDetail : []),
        "codeKb",
      ) !== null,
  );
  if (hasIdleDetail) {
    lines.push("", "### Idle PSS breakdown (MB, median)", "");
    lines.push(
      "| Component | " + primary.join(" | ") + " |",
      "| --- | " + primary.map(() => "---").join(" | ") + " |",
    );
    for (const [title, key] of [
      ["Java Heap", "javaHeapKb"],
      ["Native Heap", "nativeHeapKb"],
      ["Code (DEX/OAT)", "codeKb"],
      ["Graphics", "graphicsKb"],
    ] as const) {
      lines.push(
        `| ${title} | ${primary
          .map((label) => {
            const v = detailField(
              label,
              (m) => (Array.isArray(m.pssIdleDetail) ? m.pssIdleDetail : []),
              key,
            );
            return v ? (v.median / 1024).toFixed(1) : "-";
          })
          .join(" | ")} |`,
      );
    }
  }

  const installMeta = (label: string) =>
    metas.find((m) => m.label === label && !m.incomplete && m.install)?.install;
  if (primary.some((label) => installMeta(label))) {
    lines.push("", "## APK, DEX layout, and ART compile mode", "");
    lines.push(
      "| App | APK | DEX files | Startup classes.dex | Total DEX | Baseline profile | Compile mode | dexopt status |",
      "| --- | ---: | ---: | ---: | ---: | --- | --- | --- |",
    );
    for (const label of primary) {
      const ins = installMeta(label);
      if (!ins) continue;
      const apkMb =
        typeof ins.apkBytes === "number" ? `${(ins.apkBytes / 1024 / 1024).toFixed(2)} MB` : "-";
      const dexCount = Array.isArray(ins.dexFiles) ? String(ins.dexFiles.length) : "-";
      const startupKb =
        typeof ins.startupDexBytes === "number" && ins.startupDexBytes > 0
          ? `${Math.round(ins.startupDexBytes / 1024)} KB`
          : "-";
      const totalDexKb =
        typeof ins.totalDexBytes === "number" && ins.totalDexBytes > 0
          ? `${Math.round(ins.totalDexBytes / 1024)} KB`
          : "-";
      const prof =
        typeof ins.hasBaselineProfile === "boolean"
          ? ins.hasBaselineProfile
            ? `yes (${String(ins.profileInstallMethod ?? "installed")})`
            : "no"
          : "-";
      const mode = String(ins.compileMode ?? "speed");
      const statusMatch = /\[status=([^\]]+)\]/.exec(String(ins.dexopt ?? ""));
      const dexoptStatus = statusMatch ? statusMatch[1]! : "-";
      lines.push(
        `| ${label} | ${apkMb} | ${dexCount} | ${startupKb} | ${totalDexKb} | ${prof} | ${mode} | ${dexoptStatus} |`,
      );
    }
  }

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
          `| ${CASE_NAMES[caseName] ?? caseName} | ${a} | ${fmtMs(va.median)} | ${fmtMs(vb.median)} | ${(((vb.median - va.median) / va.median) * 100).toFixed(1)}% |`,
        );
      }
    }
  }

  lines.push("", "## Failed or missed runs (all listed, none dropped)", "");
  const failedRuns = samples.filter((sample) => !sample.ok);
  if (!failedRuns.length) lines.push("None.");
  for (const sample of failedRuns)
    lines.push(
      `- round ${sample.round} ${sample.label} ${sample.case} #${sample.rep}: ${sample.reason}`,
    );
  const incomplete = metas.filter((meta) => meta.incomplete);
  for (const meta of incomplete)
    lines.push(`- round ${meta.round} ${meta.label}: chunk did not finish (no meta.json)`);

  lines.push("", "## Chunks", "");
  for (const meta of metas.filter((meta) => !meta.incomplete))
    lines.push(
      `- round ${meta.round} ${meta.label}: ${meta.startedAt} to ${meta.finishedAt}; compile(${String(meta.install?.compileMode ?? "speed")}): ${meta.install?.compile} in ${meta.install?.compileMs} ms; profile=${String(meta.install?.profileInstallMethod ?? "none")}; pair check ${meta.pairCheck}; hz=${String(meta.activeRefreshRateHz ?? "?")} (120Hz=${String(meta.verified120Hz ?? "?")}); clockRtt=${String(meta.clockRttMs ?? "?")}ms; host ${meta.hostLoad}`,
    );

  const markdown = `${lines.join("\n")}\n`;
  NodeFS.writeFileSync(outPath, markdown);
  NodeFS.writeFileSync(
    NodePath.join(NodePath.dirname(outPath), "samples-all.json"),
    JSON.stringify(samples),
  );
  if (gateSummary) {
    NodeFS.writeFileSync(
      NodePath.join(NodePath.dirname(outPath), "gate-summary.json"),
      JSON.stringify(gateSummary, null, 2),
    );
  }
  return { markdown, gateSummary };
}

if (import.meta.main) {
  const dir = NodePath.resolve(arg("dir"));
  const outPath = NodePath.resolve(arg("out", NodePath.join(dir, "results.md")));
  const baseLabel = arg("base", "") || undefined;
  const candLabel = arg("candidate", "") || undefined;
  const targetArg = arg("target", "auto");
  const target = targetArg === "phone" || targetArg === "emulator" ? targetArg : ("auto" as const);
  const { markdown } = generateReport({ dir, outPath, baseLabel, candLabel, target });
  console.log(markdown);
}
