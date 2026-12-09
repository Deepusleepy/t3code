#!/usr/bin/env node
// @effect-diagnostics nodeBuiltinImport:off globalTimers:off globalDate:off globalConsole:off globalJsonInEffect:off - host-side adb automation with plain Node APIs.
/**
 * Perf lab: drives one installed app on the emulator through scripts/perf's flows; writes raw.json.
 * Usage: node scripts/perf/bench.ts --app mobile|nitro --apk FILE --out DIR [--control 7357].
 */
import * as NodeChildProcess from "node:child_process";
import * as NodeFS from "node:fs";
import * as NodePath from "node:path";

interface AppSpec {
  readonly pkg: string;
  readonly scheme: string;
  /** Link that pairs the app with the perf server. */
  readonly pairLink: (pairingUrl: string) => string;
}

const APPS: Record<string, AppSpec> = {
  mobile: {
    pkg: "com.t3tools.t3code",
    scheme: "t3code",
    pairLink: (url) =>
      `t3code://connections/new?pairingUrl=${encodeURIComponent(url)}&autoConnect=1`,
  },
  nitro: {
    pkg: "com.t3tools.nitrotrial",
    scheme: "t3nitro",
    pairLink: (url) => `t3nitro://connections/new?pairingUrl=${encodeURIComponent(url)}`,
  },
};

APPS["mobile-variant"] = APPS.mobile!;

function arg(name: string, fallback?: string): string {
  const index = process.argv.indexOf(`--${name}`);
  const value = index >= 0 ? process.argv[index + 1] : undefined;
  if (value !== undefined) return value;
  if (fallback !== undefined) return fallback;
  throw new Error(`--${name} is required`);
}

const appName = arg("app");
const app = APPS[appName];
if (!app) throw new Error(`unknown app ${appName}`);
const apk = arg("apk");
const out = NodePath.resolve(arg("out"));
const controlPort = Number(arg("control", "7357"));
const COLD = Number(arg("cold", "12"));
const REPS = Number(arg("reps", "6"));
NodeFS.mkdirSync(out, { recursive: true });

const sleep = (ms: number) => new Promise<void>((resolve) => setTimeout(resolve, ms));
const runLog: string[] = [];
const log = (message: string) => {
  const line = `[bench ${appName} ${new Date().toISOString()}] ${message}`;
  runLog.push(line);
  console.log(line);
};

function adb(args: ReadonlyArray<string>, timeoutMs = 120_000): string {
  const result = NodeChildProcess.spawnSync("adb", [...args], {
    encoding: "utf8",
    timeout: timeoutMs,
    maxBuffer: 64 * 1024 * 1024,
  });
  if (result.error) throw result.error;
  return `${result.stdout ?? ""}${result.stderr ?? ""}`;
}
const shell = (command: string, timeoutMs?: number) => adb(["shell", command], timeoutMs);

async function control(path: string, method = "GET"): Promise<any> {
  const response = await fetch(`http://127.0.0.1:${controlPort}${path}`, { method });
  if (!response.ok) throw new Error(`control ${path}: ${response.status} ${await response.text()}`);
  return await response.json();
}

interface LogLine {
  readonly t: number; // device epoch seconds * 1000
  readonly text: string;
}
const lines: LogLine[] = [];
const keptLog = NodeFS.createWriteStream(NodePath.join(out, "logcat.txt"));
const KEEP =
  /T3PERF|ActivityTaskManager|ActivityManager: (Start proc|Killing|Process|ANR)|AndroidRuntime|FATAL|ReactNativeJS|T3Startup|libc\s|DEBUG\s|Choreographer/;
adb(["logcat", "-c"]);
const logcat = NodeChildProcess.spawn("adb", ["logcat", "-v", "epoch"], {
  stdio: ["ignore", "pipe", "ignore"],
});
let partial = "";
logcat.stdout.on("data", (chunk: Buffer) => {
  const text = partial + chunk.toString("utf8");
  const parts = text.split("\n");
  partial = parts.pop() ?? "";
  for (const raw of parts) {
    const match = /^\s*(\d+)\.(\d{3})\s+(.*)$/.exec(raw);
    if (!match) continue;
    const line = { t: Number(match[1]) * 1000 + Number(match[2]), text: match[3]! };
    lines.push(line);
    if (KEEP.test(line.text)) keptLog.write(`${raw}\n`);
  }
});

const cursor = () => lines.length;
async function waitFor(pattern: RegExp, from: number, timeoutMs: number): Promise<LogLine | null> {
  const deadline = Date.now() + timeoutMs;
  let index = from;
  for (;;) {
    for (; index < lines.length; index++)
      if (pattern.test(lines[index]!.text)) return lines[index]!;
    if (Date.now() > deadline) return null;
    await sleep(100);
  }
}
function findAfter(pattern: RegExp, from: number): LogLine | null {
  for (let index = from; index < lines.length; index++)
    if (pattern.test(lines[index]!.text)) return lines[index]!;
  return null;
}

const escapeRe = (value: string) => value.replace(/[.*+?^${}()|[\]\\]/g, "\\$&");
const START_RE = new RegExp(`START u0 .*${escapeRe(app.pkg)}`);
const PROC_RE = new RegExp(`Start proc \\d+:${escapeRe(app.pkg)}/`);
const HOME_RE = /T3PERF home-rows/;
const threadRe = (env: string, thread: string) =>
  new RegExp(`T3PERF thread-rows ${escapeRe(env)}:${escapeRe(thread)}`);
const ANY_THREAD_RE = /T3PERF thread-rows/;
// The system waits up to 500 ms for a launcher that does not pause before it starts the app.
const LAUNCHER_PAUSE_TIMEOUT_RE =
  /Activity pause timeout for ActivityRecord\{\S+ u0 com\.google\.android\.apps\.nexuslauncher/;

let component = "";
function resolveComponent(): string {
  const outText = shell(
    `cmd package resolve-activity --brief -c android.intent.category.LAUNCHER ${app.pkg}`,
  );
  const last = outText.trim().split("\n").at(-1)!.trim();
  if (!last.includes("/")) throw new Error(`no launcher activity for ${app.pkg}: ${outText}`);
  return last;
}

function parseAmStart(text: string) {
  const total = /TotalTime:\s*(\d+)/.exec(text);
  const wait = /WaitTime:\s*(\d+)/.exec(text);
  const launchState = /LaunchState:\s*(\w+)/.exec(text);
  return {
    totalTime: total ? Number(total[1]) : null,
    waitTime: wait ? Number(wait[1]) : null,
    launchState: launchState?.[1] ?? null,
  };
}

function forceStop() {
  shell(`am force-stop ${app.pkg}`);
}
function pid(): string {
  return shell(`pidof ${app.pkg}`).trim();
}
function launchCold() {
  return parseAmStart(shell(`am start -W -S -n ${component}`));
}
function launchLauncher() {
  return parseAmStart(
    shell(
      `am start -W -a android.intent.action.MAIN -c android.intent.category.LAUNCHER -n ${component}`,
    ),
  );
}
function openLink(url: string) {
  return parseAmStart(shell(`am start -W -a android.intent.action.VIEW -d '${url}' ${app.pkg}`));
}
function back() {
  shell("input keyevent KEYCODE_BACK");
}
function home() {
  shell("input keyevent KEYCODE_HOME");
}

function screenshot(name: string) {
  try {
    const result = NodeChildProcess.spawnSync("adb", ["exec-out", "screencap", "-p"], {
      maxBuffer: 64 * 1024 * 1024,
      timeout: 30_000,
    });
    if (result.stdout && result.stdout.length > 0)
      NodeFS.writeFileSync(NodePath.join(out, `${name}.png`), result.stdout);
  } catch {}
}
function uiDump(name: string) {
  try {
    shell("uiautomator dump /sdcard/ui.xml", 30_000);
    NodeFS.writeFileSync(NodePath.join(out, `${name}.xml`), shell("cat /sdcard/ui.xml"));
  } catch {}
}

function pssKb(): number | null {
  const text = shell(`dumpsys meminfo ${app.pkg}`);
  const match = /TOTAL PSS:\s*(\d+)/.exec(text) ?? /^\s*TOTAL\s+(\d+)/m.exec(text);
  return match ? Number(match[1]) : null;
}

interface GfxSummary {
  readonly totalFrames: number | null;
  readonly jankyFrames: number | null;
  readonly jankyPercent: number | null;
  readonly p50: number | null;
  readonly p90: number | null;
  readonly p95: number | null;
  readonly p99: number | null;
  readonly missedVsync: number | null;
  readonly slowUiThread: number | null;
  readonly slowDraw: number | null;
  readonly frameDeadlineMissed: number | null;
}
function gfxReset() {
  shell(`dumpsys gfxinfo ${app.pkg} reset`);
}
function gfxSummary(label: string): GfxSummary {
  const text = shell(`dumpsys gfxinfo ${app.pkg}`);
  NodeFS.appendFileSync(NodePath.join(out, "gfxinfo.txt"), `\n===== ${label}\n${text}`);
  // The app-wide summary is the first block, before any per-window "Profile data" section.
  const head = text.split(/\n\s*Profile data in ms|\n\s*View hierarchy/)[0]!;
  const number = (re: RegExp) => {
    const match = re.exec(head);
    return match ? Number(match[1]) : null;
  };
  return {
    totalFrames: number(/Total frames rendered:\s*(\d+)/),
    jankyFrames: number(/Janky frames:\s*(\d+)/),
    jankyPercent: number(/Janky frames:\s*\d+\s*\(([\d.]+)%\)/),
    p50: number(/50th percentile:\s*(\d+)ms/),
    p90: number(/90th percentile:\s*(\d+)ms/),
    p95: number(/95th percentile:\s*(\d+)ms/),
    p99: number(/99th percentile:\s*(\d+)ms/),
    missedVsync: number(/Number Missed Vsync:\s*(\d+)/),
    slowUiThread: number(/Number Slow UI thread:\s*(\d+)/),
    slowDraw: number(/Number Slow issue draw commands:\s*(\d+)/),
    frameDeadlineMissed: number(/Number Frame deadline missed:\s*(\d+)/),
  };
}

/**
 * Per-frame timings from `dumpsys gfxinfo <pkg> framestats` (ns timestamps, one row per frame, the
 * newest ~120 frames per window). `collectFrames` is called every ~0.5-1.5 s during a scenario and
 * dedupes by IntendedVsync, so no frame is lost to the 120-frame ring. Rows with Flags != 0 (frames
 * the platform marks invalid / first draw / resize) are skipped as Android's own tooling does.
 */
interface FrameRow {
  readonly intended: number;
  readonly totalMs: number; // IntendedVsync -> FrameCompleted
  readonly uiMs: number; // IntendedVsync -> SyncQueued: main-thread latency + input/anim/traversal/record
  readonly renderMs: number; // SyncStart -> SwapBuffers: RenderThread sync + issuing draw commands
  readonly gpuMs: number; // SwapBuffers -> FrameCompleted: buffer swap and GPU (swiftshader here)
  readonly deadlineMs: number | null; // IntendedVsync -> FrameDeadline when the column exists
}
let frameRows = new Map<number, FrameRow>();
let lastSeen: number[] = [];
let frameBaseline = new Set<number>();
/** Starts a scenario: frames already in the ring buffer are excluded from it. */
function framesReset() {
  collectFrames(false);
  frameBaseline = new Set(lastSeen);
  frameRows = new Map();
}
function collectFrames(record = true) {
  const text = shell(`dumpsys gfxinfo ${app.pkg} framestats`);
  const seen: number[] = [];
  for (const section of text.split("---PROFILEDATA---")) {
    const rowsText = section.trim().split("\n");
    const headerIndex = rowsText.findIndex((line) => line.startsWith("Flags,"));
    if (headerIndex < 0) continue;
    const cols = rowsText[headerIndex]!.split(",").map((c) => c.trim());
    const at = (name: string) => cols.indexOf(name);
    const iFlags = at("Flags");
    const iIntended = at("IntendedVsync");
    const iSyncQueued = at("SyncQueued");
    const iSyncStart = at("SyncStart");
    const iSwap = at("SwapBuffers");
    const iCompleted = at("FrameCompleted");
    const iDeadline = at("FrameDeadline");
    for (const line of rowsText.slice(headerIndex + 1)) {
      const v = line.split(",").map((c) => Number(c.trim()));
      if (v.length < cols.length - 1 || !Number.isFinite(v[iIntended]!)) continue;
      const intended = v[iIntended]!;
      seen.push(intended);
      if (!record || v[iFlags] !== 0 || frameBaseline.has(intended)) continue;
      const ms = (a: number, b: number) => (v[b]! - v[a]!) / 1e6;
      if (!(v[iCompleted]! > 0) || !(v[iSwap]! > 0)) continue;
      frameRows.set(intended, {
        intended,
        totalMs: ms(iIntended, iCompleted),
        uiMs: ms(iIntended, iSyncQueued),
        renderMs: ms(iSyncStart, iSwap),
        gpuMs: ms(iSwap, iCompleted),
        deadlineMs: iDeadline >= 0 && v[iDeadline]! > 0 ? ms(iIntended, iDeadline) : null,
      });
    }
  }
  lastSeen = seen;
}
function pct(sorted: number[], p: number): number | null {
  if (sorted.length === 0) return null;
  return sorted[Math.min(sorted.length - 1, Math.ceil(p * sorted.length) - 1)]!;
}
function framesSummary(label: string, wallMs: number) {
  collectFrames();
  const rows = [...frameRows.values()].sort((a, b) => a.intended - b.intended);
  NodeFS.appendFileSync(
    NodePath.join(out, "frames.jsonl"),
    `${JSON.stringify({ label, wallMs, rows })}\n`,
  );
  const sorted = (pick: (row: FrameRow) => number) => rows.map(pick).sort((a, b) => a - b);
  const total = sorted((r) => r.totalMs);
  const ui = sorted((r) => r.uiMs);
  const render = sorted((r) => r.renderMs);
  const gpu = sorted((r) => r.gpuMs);
  const VSYNC = 1000 / 60;
  const share = (count: number) => (rows.length ? (100 * count) / rows.length : null);
  return {
    fsFrames: rows.length,
    fsFps: wallMs > 0 ? (1000 * rows.length) / wallMs : null,
    fsJankPct: share(rows.filter((r) => r.totalMs > (r.deadlineMs ?? VSYNC)).length),
    fsUiOver16Pct: share(rows.filter((r) => r.uiMs > VSYNC).length),
    fsTotalP50: pct(total, 0.5),
    fsTotalP90: pct(total, 0.9),
    fsTotalP99: pct(total, 0.99),
    fsUiP50: pct(ui, 0.5),
    fsUiP90: pct(ui, 0.9),
    fsUiP99: pct(ui, 0.99),
    fsRenderP50: pct(render, 0.5),
    fsRenderP90: pct(render, 0.9),
    fsGpuP50: pct(gpu, 0.5),
    fsGpuP90: pct(gpu, 0.9),
  };
}

const results: Record<string, unknown> = {
  app: appName,
  pkg: app.pkg,
  apk: NodePath.basename(apk),
  apkBytes: NodeFS.statSync(apk).size,
  startedAt: new Date().toISOString(),
  samples: {} as Record<string, Array<Record<string, unknown>>>,
  notes: [] as string[],
};
const samples = results.samples as Record<string, Array<Record<string, unknown>>>;
const notes = results.notes as string[];
/** The package of the focused window, so samples taken under a system dialog can be told apart. */
function focusedPackage(): string {
  const text = shell("dumpsys window | grep -m1 mCurrentFocus");
  const match =
    /u0 ([\w.]+)\//.exec(text) ?? /(Application Not Responding|isn't responding)/.exec(text);
  return match ? match[1]! : text.trim().slice(0, 80);
}
const add = (metric: string, sample: Record<string, unknown>) => {
  const focus = focusedPackage();
  // Unknown (no mCurrentFocus line) is kept as unknown rather than counted as covered.
  sample = { ...sample, focus, focusApp: focus === "" ? undefined : focus === app.pkg };
  if (focus !== "" && focus !== app.pkg)
    log(`WARNING ${metric}: focused window is ${focus}, not ${app.pkg}`);
  (samples[metric] ??= []).push(sample);
  log(`${metric} ${JSON.stringify(sample)}`);
  NodeFS.writeFileSync(NodePath.join(out, "raw.json"), JSON.stringify(results, null, 2));
};

/** ms from the ActivityTaskManager START line to `line`, or null. */
function sinceStart(from: number, line: LogLine | null): number | null {
  const start = findAfter(START_RE, from);
  if (!start || !line) return null;
  return line.t - start.t;
}

async function coldToHome(label: string, timeoutMs = 60_000) {
  const from = cursor();
  const am = launchCold();
  const homeLine = await waitFor(HOME_RE, from, timeoutMs);
  const proc = findAfter(PROC_RE, from);
  const sample = {
    label,
    ...am,
    homeContentMs: sinceStart(from, homeLine),
    homeContentFromProcMs: proc && homeLine ? homeLine.t - proc.t : null,
    homeSeen: homeLine !== null,
  };
  return sample;
}

/**
 * Visual completeness: a device-side screencap loop keeps the content band (14%..80% of height) of
 * each frame, named by device realtime ns. Complete = first capture after which every capture is
 * within 0.3% of sampled pixels of the last (right 6% ignored: scrollbars). Resolution = interval.
 */
const CAP_DIR = "/data/local/tmp/perfcap";
let capGeometry: {
  width: number;
  height: number;
  rowBytes: number;
  row0: number;
  rows: number;
} | null = null;
function capSetup() {
  // The frame size screencap really writes (header: width, height, format as uint32 LE).
  const probe = NodeChildProcess.spawnSync("adb", ["exec-out", "screencap"], {
    maxBuffer: 128 * 1024 * 1024,
    timeout: 30_000,
  });
  const header = probe.stdout as Buffer;
  const width = header.readUInt32LE(0);
  const height = header.readUInt32LE(4);
  const format = header.readUInt32LE(8);
  if (format !== 1) notes.push(`screencap pixel format ${format}, expected 1 (RGBA_8888)`);
  const clock = shell("date +%s%N").trim();
  if (!/^\d{18,}$/.test(clock)) notes.push(`device date +%s%N printed "${clock}"`);
  const rowBytes = width * 4;
  const row0 = Math.round(height * 0.14);
  const rows = Math.round(height * 0.66);
  capGeometry = { width, height, rowBytes, row0, rows };
  const script = [
    "#!/system/bin/sh",
    `rm -rf ${CAP_DIR}; mkdir -p ${CAP_DIR}`,
    "end=$(( $(date +%s) + $1 ))",
    "touch " + CAP_DIR + "/.ready",
    'while [ "$(date +%s)" -lt "$end" ]; do',
    "  t=$(date +%s%N)",
    `  screencap | dd bs=${rowBytes} skip=${row0} count=${rows} of=${CAP_DIR}/$t.raw 2>/dev/null`,
    "done",
    `touch ${CAP_DIR}/.done`,
  ].join("\n");
  const local = NodePath.join(out, "cap.sh");
  NodeFS.writeFileSync(local, `${script}\n`);
  adb(["push", local, "/data/local/tmp/perfcap.sh"]);
  results.capture = capGeometry;
}
function capStart(seconds: number) {
  shell(`rm -rf ${CAP_DIR}`);
  const child = NodeChildProcess.spawn(
    "adb",
    ["shell", `sh /data/local/tmp/perfcap.sh ${seconds}`],
    {
      stdio: "ignore",
    },
  );
  const done = new Promise<void>((resolve) => child.on("exit", () => resolve()));
  return done;
}
async function capReady() {
  for (let i = 0; i < 50; i++) {
    if (shell(`ls ${CAP_DIR}/.ready 2>/dev/null`).includes(".ready")) return;
    await sleep(50);
  }
}
interface VisualResult {
  readonly visualMs: number | null;
  readonly captures: number;
  readonly intervalMs: number | null;
  readonly firstCaptureMs: number | null;
  readonly visualFirstMs?: number | null;
}
function capAnalyze(startLine: LogLine | null, label: string): VisualResult {
  const local = NodePath.join(out, "cap-tmp");
  NodeFS.rmSync(local, { recursive: true, force: true });
  adb(["pull", CAP_DIR, local], 300_000);
  shell(`rm -rf ${CAP_DIR}`);
  const dir = NodeFS.existsSync(NodePath.join(local, "perfcap"))
    ? NodePath.join(local, "perfcap")
    : local;
  const files = NodeFS.readdirSync(dir)
    .filter((name) => /^\d+\.raw$/.test(name))
    .sort((a, b) => (BigInt(a.slice(0, -4)) < BigInt(b.slice(0, -4)) ? -1 : 1));
  const geometry = capGeometry!;
  const expected = geometry.rowBytes * geometry.rows;
  const frames = files
    .map((name) => ({
      t: Number(BigInt(name.slice(0, -4)) / 1_000_000n),
      buf: NodeFS.readFileSync(NodePath.join(dir, name)),
    }))
    .filter((frame) => frame.buf.length === expected);
  NodeFS.rmSync(local, { recursive: true, force: true });
  if (frames.length < 2 || !startLine) {
    return { visualMs: null, captures: frames.length, intervalMs: null, firstCaptureMs: null };
  }
  const last = frames.at(-1)!.buf;
  const usableWidth = Math.floor(geometry.width * 0.94);
  const differs = (buf: Buffer) => {
    let changed = 0;
    let sampled = 0;
    for (let row = 0; row < geometry.rows; row += 3) {
      const base = row * geometry.rowBytes;
      for (let x = 0; x < usableWidth; x += 3) {
        const i = base + x * 4;
        sampled++;
        if (
          Math.abs(buf[i]! - last[i]!) > 24 ||
          Math.abs(buf[i + 1]! - last[i + 1]!) > 24 ||
          Math.abs(buf[i + 2]! - last[i + 2]!) > 24
        )
          changed++;
      }
    }
    return changed / sampled;
  };
  const diffs = frames.map((frame) => differs(frame.buf));
  // First repetition of each scenario: keep every capture as a 1/8-scale grey PGM to see the states.
  if (/-(0|1)$/.test(label)) {
    const thumbs = NodePath.join(out, "visual", label);
    NodeFS.mkdirSync(thumbs, { recursive: true });
    const tw = Math.floor(geometry.width / 8);
    const th = Math.floor(geometry.rows / 8);
    for (const frame of frames) {
      const pixels = Buffer.alloc(tw * th);
      for (let y = 0; y < th; y++)
        for (let x = 0; x < tw; x++) {
          const i = y * 8 * geometry.rowBytes + x * 8 * 4;
          pixels[y * tw + x] = Math.round(
            0.299 * frame.buf[i]! + 0.587 * frame.buf[i + 1]! + 0.114 * frame.buf[i + 2]!,
          );
        }
      NodeFS.writeFileSync(
        NodePath.join(thumbs, `${String(frame.t - startLine.t).padStart(6, "0")}.pgm`),
        Buffer.concat([Buffer.from(`P5\n${tw} ${th}\n255\n`), pixels]),
      );
    }
  }
  // First capture at or after START that already matches the final screen (before any later transient
  // change such as a layout shift); visualMs is when the band stopped changing for good.
  const firstMatch = frames.findIndex(
    (frame, index) => frame.t >= startLine.t && diffs[index]! < 0.003,
  );
  let stableFrom = frames.length - 1;
  while (stableFrom > 0 && diffs[stableFrom - 1]! < 0.003) stableFrom--;
  const gaps = frames.slice(1).map((frame, index) => frame.t - frames[index]!.t);
  gaps.sort((a, b) => a - b);
  NodeFS.appendFileSync(
    NodePath.join(out, "visual.jsonl"),
    `${JSON.stringify({ label, start: startLine.t, frames: frames.map((frame, index) => [frame.t - startLine.t, Number(diffs[index]!.toFixed(4))]) })}\n`,
  );
  return {
    visualMs: frames[stableFrom]!.t - startLine.t,
    visualFirstMs: firstMatch >= 0 ? frames[firstMatch]!.t - startLine.t : null,
    captures: frames.length,
    intervalMs: gaps[Math.floor(gaps.length / 2)] ?? null,
    firstCaptureMs: frames[0]!.t - startLine.t,
  };
}
async function visualRun(
  seconds: number,
  action: () => void,
  marker: RegExp | null,
  label: string,
) {
  const done = capStart(seconds);
  await capReady();
  await sleep(150);
  const from = cursor();
  action();
  const markerLine = marker ? await waitFor(marker, from, seconds * 1000) : null;
  await done;
  const start = findAfter(START_RE, from);
  const visual = capAnalyze(start, label);
  return {
    ...visual,
    markerMs: start && markerLine ? markerLine.t - start.t : null,
  };
}

async function pair() {
  for (let attempt = 1; attempt <= 3; attempt++) {
    const { url } = await control("/pairing", "POST");
    log(`pairing attempt ${attempt}`);
    forceStop();
    await sleep(1_000);
    // A cold link start: the pairing form opens and (perf build) connects at once.
    const from = cursor();
    openLink(app.pairLink(url));
    await sleep(attempt === 1 ? 25_000 : 35_000);
    screenshot(`pair-${attempt}-after-link`);
    uiDump(`pair-${attempt}-after-link`);
    const sawHome = findAfter(HOME_RE, from);
    const first = await coldToHome(`pair-check-${attempt}`, 60_000);
    screenshot(`pair-${attempt}-relaunch`);
    if (first.homeSeen) {
      log(`paired (home rows seen; during link: ${sawHome !== null})`);
      return true;
    }
    uiDump(`pair-${attempt}-relaunch`);
  }
  notes.push("pairing failed: no home-rows marker after 3 attempts");
  return false;
}

async function main() {
  log(`installing ${apk}`);
  log(adb(["install", "-r", "-g", apk], 300_000).trim());
  shell(`pm grant ${app.pkg} android.permission.POST_NOTIFICATIONS`);
  component = resolveComponent();
  results.component = component;
  log(`component ${component}`);
  const info = await control("/info");
  results.server = info;
  const env = info.environmentId as string;
  const threads = info.threads as Record<string, string>;
  const threadLink = (thread: string) => `${app.scheme}://threads/${env}/${thread}`;

  if (!(await pair())) {
    log("pairing failed; stopping");
    return;
  }
  await sleep(5_000);

  // Warm-up: one cold start whose numbers are kept under their own label, outside the stats.
  add("warmup_cold_start", await coldToHome("warmup"));
  await sleep(4_000);

  const threadKeys = ["short", "rows400", "rows3000", "markdown"] as const;
  // --only visual skips sections 1-7 (a quick diagnostic run of the capture-based measurement).
  if (arg("only", "") !== "visual") {
    // 1. Cold start to Home.
    for (let rep = 1; rep <= COLD; rep++) {
      const sample = await coldToHome(`cold-${rep}`);
      await sleep(3_000);
      const pss = pssKb();
      add("cold_start", { ...sample, pssHomeKb: pss });
      if (rep === 1) screenshot("home-after-cold");
      await sleep(1_000);
    }

    // 2. Thread open in a running process. Each round: cold start to Home, open the thread once
    // (first open in this process: the client reads its disk cache, then the server), go back,
    // then (first round only) REPS cached reopens in the same process.
    const FIRST_REPS = Number(arg("first-reps", "5"));
    for (const key of threadKeys) {
      const thread = threads[key]!;
      const re = threadRe(env, thread);
      for (let round = 1; round <= FIRST_REPS; round++) {
        await coldToHome(`pre-${key}-${round}`);
        await sleep(3_000);
        const reopenCount = round === 1 ? REPS : 0;
        for (let rep = 0; rep <= reopenCount; rep++) {
          const from = cursor();
          const am = openLink(threadLink(thread));
          const shown = await waitFor(re, from, 30_000);
          add(rep === 0 ? `thread_open_first_${key}` : `thread_open_cached_${key}`, {
            round,
            rep,
            ...am,
            rowsMs: sinceStart(from, shown),
            seen: shown !== null,
          });
          if (rep === 0 && round === 1) screenshot(`thread-${key}`);
          await sleep(2_500);
          back();
          await sleep(2_000);
        }
      }
    }

    // 3. Thread open after process death: a cold link start straight into the thread.
    for (const key of threadKeys) {
      const thread = threads[key]!;
      const re = threadRe(env, thread);
      for (let rep = 1; rep <= REPS; rep++) {
        forceStop();
        await sleep(1_500);
        const from = cursor();
        const am = openLink(threadLink(thread));
        const shown = await waitFor(re, from, 60_000);
        const proc = findAfter(PROC_RE, from);
        add(`thread_open_killed_${key}`, {
          rep,
          ...am,
          rowsMs: sinceStart(from, shown),
          rowsFromProcMs: proc && shown ? shown.t - proc.t : null,
          seen: shown !== null,
        });
        await sleep(3_000);
      }
    }

    // 4. Jank while scrolling the 3,000-message thread (history pages load on the way up).
    {
      const thread = threads.rows3000!;
      // `wm size` prints the physical size, then any override; input coordinates use the latter.
      const size = [...shell("wm size").matchAll(/(\d+)x(\d+)/g)].at(-1) ?? ["", "1440", "3120"];
      const width = Number(size[1]);
      const height = Number(size[2]);
      const x = Math.round(width / 2);
      for (let rep = 1; rep <= Math.max(5, REPS - 1); rep++) {
        forceStop();
        await sleep(1_000);
        const from = cursor();
        openLink(threadLink(thread));
        await waitFor(threadRe(env, thread), from, 60_000);
        await sleep(4_000);
        gfxReset();
        framesReset();
        const scrollStart = Date.now();
        for (let swipe = 0; swipe < 12; swipe++) {
          // Finger moves down: the feed scrolls toward older messages.
          shell(
            `input swipe ${x} ${Math.round(height * 0.3)} ${x} ${Math.round(height * 0.75)} 250`,
          );
          await sleep(450);
          collectFrames();
        }
        for (let swipe = 0; swipe < 6; swipe++) {
          shell(
            `input swipe ${x} ${Math.round(height * 0.75)} ${x} ${Math.round(height * 0.3)} 250`,
          );
          await sleep(450);
          collectFrames();
        }
        await sleep(1_000);
        const scrollWall = Date.now() - scrollStart;
        add("jank_scroll_rows3000", {
          rep,
          ...gfxSummary(`scroll-${rep}`),
          ...framesSummary(`scroll-${rep}`, scrollWall),
        });
        if (rep === 1) screenshot("scroll-after");
      }
      add("pss_after_scroll", { kb: pssKb() });
    }

    // 5. Jank while a ~20 KB markdown reply streams in small chunks.
    {
      const thread = threads.stream!;
      for (let rep = 1; rep <= Math.max(5, REPS - 1); rep++) {
        forceStop();
        await sleep(1_000);
        const from = cursor();
        openLink(threadLink(thread));
        await waitFor(threadRe(env, thread), from, 60_000);
        await sleep(4_000);
        gfxReset();
        framesReset();
        const startedAt = Date.now();
        await control("/stream?ms=25&chunk=24&bytes=20000", "POST");
        for (let i = 0; i < 3; i++) {
          await sleep(1_000);
          collectFrames();
        }
        for (;;) {
          const status = await control("/stream-status");
          if (status.settled) break;
          if (Date.now() - startedAt > 120_000) {
            notes.push(`stream rep ${rep} did not settle in 120 s`);
            break;
          }
          await sleep(500);
          collectFrames();
        }
        const streamMs = Date.now() - startedAt;
        await sleep(1_500);
        add("jank_stream", {
          rep,
          streamMs,
          ...gfxSummary(`stream-${rep}`),
          ...framesSummary(`stream-${rep}`, Date.now() - startedAt),
        });
        if (rep === 1) screenshot("stream-after");
      }
      add("pss_after_stream", { kb: pssKb() });
    }

    // 6. Resume after backgrounding (process alive), on the 400-message thread.
    {
      const thread = threads.rows400!;
      forceStop();
      await sleep(1_000);
      const from0 = cursor();
      openLink(threadLink(thread));
      await waitFor(threadRe(env, thread), from0, 60_000);
      await sleep(3_000);
      for (let rep = 1; rep <= Math.max(5, REPS - 1); rep++) {
        home();
        await sleep(10_000);
        const before = pid();
        const fromResume = cursor();
        const am = launchLauncher();
        await sleep(2_000);
        add("resume_background_10s", {
          rep,
          ...am,
          samePid: before !== "" && before === pid(),
          launcherPauseTimeout: findAfter(LAUNCHER_PAUSE_TIMEOUT_RE, fromResume) !== null,
        });
        if (rep === 1) screenshot("resume-background");
        await sleep(2_000);
      }
    }

    // 7. Resume after the system kills the backgrounded process (am kill), from the launcher.
    {
      const thread = threads.rows400!;
      const re = threadRe(env, thread);
      for (let rep = 1; rep <= Math.max(5, REPS - 1); rep++) {
        forceStop();
        await sleep(1_000);
        const from0 = cursor();
        openLink(threadLink(thread));
        await waitFor(re, from0, 60_000);
        await sleep(3_000);
        home();
        await sleep(2_000);
        shell(`am kill ${app.pkg}`);
        await sleep(1_500);
        const killed = pid() === "";
        const from = cursor();
        const am = launchLauncher();
        const threadLine = await waitFor(re, from, 20_000);
        const anyThread = findAfter(ANY_THREAD_RE, from);
        const homeLine = findAfter(HOME_RE, from);
        add("resume_after_kill", {
          rep,
          killed,
          ...am,
          reopenedThread: threadLine !== null,
          threadRowsMs: sinceStart(from, threadLine),
          otherThreadRows: anyThread !== null && threadLine === null,
          homeRowsMs: sinceStart(from, homeLine),
          launcherPauseTimeout: findAfter(LAUNCHER_PAUSE_TIMEOUT_RE, from) !== null,
        });
        if (rep === 1) screenshot("resume-after-kill");
      }
    }
  }

  // 8. Visual completeness (screen captures; see capAnalyze), the same yardstick for every app.
  if (arg("visual", "1") === "1") {
    capSetup();
    const VREPS = Number(arg("visual-reps", "5"));
    for (let rep = 1; rep <= VREPS; rep++) {
      forceStop();
      await sleep(2_000);
      add("visual_cold_home", {
        rep,
        ...(await visualRun(9, () => launchCold(), HOME_RE, `cold-${rep}`)),
      });
      await sleep(2_000);
    }
    for (const key of threadKeys) {
      const thread = threads[key]!;
      const re = threadRe(env, thread);
      await coldToHome(`vpre-${key}`);
      await sleep(3_000);
      for (let rep = 0; rep <= VREPS; rep++) {
        const sample = await visualRun(
          5,
          () => openLink(threadLink(thread)),
          re,
          `open-${key}-${rep}`,
        );
        add(rep === 0 ? `visual_thread_first_${key}` : `visual_thread_cached_${key}`, {
          rep,
          ...sample,
        });
        back();
        await sleep(2_500);
      }
    }
    for (const key of ["rows400", "markdown"] as const) {
      const thread = threads[key]!;
      for (let rep = 1; rep <= VREPS; rep++) {
        forceStop();
        await sleep(2_000);
        const sample = await visualRun(
          10,
          () => openLink(threadLink(thread)),
          threadRe(env, thread),
          `killed-${key}-${rep}`,
        );
        add(`visual_thread_killed_${key}`, { rep, ...sample });
      }
    }
  }

  results.finishedAt = new Date().toISOString();
  NodeFS.writeFileSync(NodePath.join(out, "raw.json"), JSON.stringify(results, null, 2));
}

main()
  .catch((error) => {
    log(`ERROR ${error instanceof Error ? (error.stack ?? error.message) : String(error)}`);
    notes.push(`error: ${String(error)}`);
    process.exitCode = 1;
  })
  .finally(() => {
    try {
      screenshot("final");
      forceStop();
    } catch {}
    results.finishedAt ??= new Date().toISOString();
    NodeFS.writeFileSync(NodePath.join(out, "raw.json"), JSON.stringify(results, null, 2));
    NodeFS.writeFileSync(NodePath.join(out, "run.log"), runLog.join("\n"));
    logcat.kill();
    keptLog.end();
  });
