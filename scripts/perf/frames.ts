/** Frame times from the system's own counters, `dumpsys gfxinfo`. */
export interface FrameRow {
  readonly intendedVsync: number;
  readonly totalMs: number;
  readonly uiMs: number;
  readonly gpuMs: number | null;
}
/** Adds the frames of one `dumpsys gfxinfo <pkg> framestats`; the ones already in [into] stay single. */
export function parseFramestats(text: string, into: Map<number, FrameRow>) {
  let header: string[] | null = null;
  for (const line of text.split("\n")) {
    const trimmed = line.trim();
    if (trimmed.startsWith("Flags,")) {
      header = trimmed.split(",");
      continue;
    }
    if (!header || !/^\d/.test(trimmed)) continue;
    const cells = trimmed.split(",");
    const get = (name: string) => Number(cells[header!.indexOf(name)]);
    if (get("Flags") !== 0) continue;
    const intended = get("IntendedVsync");
    const completed = get("FrameCompleted");
    const gpu = get("GpuCompleted");
    if (!(completed > intended)) continue;
    into.set(intended, {
      intendedVsync: intended,
      totalMs: (completed - intended) / 1e6,
      uiMs: (get("SyncQueued") - get("HandleInputStart")) / 1e6,
      gpuMs: gpu > 0 ? (gpu - get("IssueDrawCommandsStart")) / 1e6 : null,
    });
  }
}
export function parseGfxinfo(text: string) {
  const number = (pattern: RegExp) => {
    const value = pattern.exec(text)?.[1];
    return value === undefined ? null : Number(value);
  };
  const histogram = (name: string) => {
    const line = new RegExp(`^${name}:(.*)$`, "m").exec(text)?.[1] ?? "";
    return [...line.matchAll(/(\d+)ms=(\d+)/g)].map(
      (match) => [Number(match[1]), Number(match[2])] as const,
    );
  };
  const frames = histogram("HISTOGRAM");
  const over = (limitMs: number) =>
    frames.filter(([bucket]) => bucket > limitMs).reduce((sum, [, count]) => sum + count, 0);
  return {
    totalFrames: number(/Total frames rendered:\s*(\d+)/),
    jankyFrames: number(/Janky frames:\s*(\d+)/),
    p50: number(/50th percentile:\s*(\d+)ms/),
    p90: number(/90th percentile:\s*(\d+)ms/),
    p99: number(/99th percentile:\s*(\d+)ms/),
    gpuP50: number(/50th gpu percentile:\s*(\d+)ms/),
    gpuP90: number(/90th gpu percentile:\s*(\d+)ms/),
    gpuP99: number(/99th gpu percentile:\s*(\d+)ms/),
    slowUiThread: number(/Number Slow UI thread:\s*(\d+)/),
    slowIssueDraw: number(/Number Slow issue draw commands:\s*(\d+)/),
    deadlineMissed: number(/Number Frame deadline missed:\s*(\d+)/),
    framesOver8ms: over(8),
    framesOver16ms: over(16),
  };
}
const pct = (sorted: number[], p: number) =>
  sorted.length
    ? sorted[Math.min(sorted.length - 1, Math.floor((p / 100) * sorted.length))]!
    : null;
export function frameSummary(rows: ReadonlyArray<FrameRow>) {
  const total = rows.map((row) => row.totalMs).sort((a, b) => a - b);
  const ui = rows.map((row) => row.uiMs).sort((a, b) => a - b);
  const gpu = rows.flatMap((row) => (row.gpuMs === null ? [] : [row.gpuMs])).sort((a, b) => a - b);
  return {
    frames: rows.length,
    totalP50: pct(total, 50),
    totalP90: pct(total, 90),
    totalP99: pct(total, 99),
    uiP50: pct(ui, 50),
    uiP90: pct(ui, 90),
    uiP99: pct(ui, 99),
    gpuP50: pct(gpu, 50),
    gpuP90: pct(gpu, 90),
    gpuP99: pct(gpu, 99),
    over8_3ms: total.filter((value) => value > 8.33).length,
    over16_7ms: total.filter((value) => value > 16.67).length,
    uiOver8_3ms: ui.filter((value) => value > 8.33).length,
  };
}
