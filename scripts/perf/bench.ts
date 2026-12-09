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
    pairLink: (url) => `t3code://connections/new?pairingUrl=${encodeURIComponent(url)}&autoConnect=1`,
  },
  nitro: {
    pkg: "com.t3tools.nitrotrial",
    scheme: "t3nitro",
    pairLink: (url) => `t3nitro://connections/new?pairingUrl=${encodeURIComponent(url)}`,
  },
};

APPS["mobile-variant"] = APPS.mobile!;
// apps/perf-compose (branch perf-compose): native Kotlin + Compose prototype. Its pairing link is also
// its "connections/new" form; compose-hermes adds hermes=1, which keeps the headless-Hermes spike on.
APPS.compose = {
  pkg: "t3.perf.compose",
  scheme: "t3perfcompose",
  pairLink: (url) => `t3perfcompose://connections/new?pairingUrl=${encodeURIComponent(url)}`,
};
APPS["compose-hermes"] = {
  ...APPS.compose,
  pairLink: (url) => `t3perfcompose://connections/new?pairingUrl=${encodeURIComponent(url)}&hermes=1`,
};
// compose-bounded: same APK; bounded=1 makes thread subscriptions ask for the server's newest window
// (acceptBoundedSnapshot), the data volume apps/mobile gets, instead of the whole thread.
APPS["compose-bounded"] = {
  ...APPS.compose,
  pairLink: (url) => `t3perfcompose://connections/new?pairingUrl=${encodeURIComponent(url)}&bounded=1`,
};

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

// ---- logcat ---------------------------------------------------------------------------------

interface LogLine {
  readonly t: number; // device epoch seconds * 1000
  readonly text: string;
}
const lines: LogLine[] = [];
const keptLog = NodeFS.createWriteStream(NodePath.join(out, "logcat.txt"));
const KEEP =
  /T3PERF|ActivityTaskManager|ActivityManager: (Start proc|Killing|Process)|AndroidRuntime|FATAL|ReactNativeJS|T3Startup|libc\s|DEBUG\s|Choreographer/;
adb(["logcat", "-c"]);
const logcat = NodeChildProcess.spawn("adb", ["logcat", "-v", "epoch"], { stdio: ["ignore", "pipe", "ignore"] });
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
async function waitFor(
  pattern: RegExp,
  from: number,
  timeoutMs: number,
): Promise<LogLine | null> {
  const deadline = Date.now() + timeoutMs;
  let index = from;
  for (;;) {
    for (; index < lines.length; index++) if (pattern.test(lines[index]!.text)) return lines[index]!;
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

// ---- device helpers -------------------------------------------------------------------------

let component = "";
function resolveComponent(): string {
  const outText = shell(`cmd package resolve-activity --brief -c android.intent.category.LAUNCHER ${app.pkg}`);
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
    shell(`am start -W -a android.intent.action.MAIN -c android.intent.category.LAUNCHER -n ${component}`),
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

// ---- results --------------------------------------------------------------------------------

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
const add = (metric: string, sample: Record<string, unknown>) => {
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

// ---- flows ----------------------------------------------------------------------------------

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

async function pair(info: any) {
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

  if (!(await pair(info))) {
    log("pairing failed; stopping");
    return;
  }
  await sleep(5_000);

  // Warm-up: one cold start whose numbers are kept under their own label, outside the stats.
  add("warmup_cold_start", await coldToHome("warmup"));
  await sleep(4_000);

  // 1. Cold start to Home.
  for (let rep = 1; rep <= COLD; rep++) {
    const sample = await coldToHome(`cold-${rep}`);
    await sleep(3_000);
    const pss = pssKb();
    add("cold_start", { ...sample, pssHomeKb: pss });
    if (rep === 1) screenshot("home-after-cold");
    await sleep(1_000);
  }

  // 2. Thread open in a running process: first open after launch, then cached reopens.
  const threadKeys = ["short", "rows400", "rows3000", "markdown"] as const;
  for (const key of threadKeys) {
    const thread = threads[key]!;
    const re = threadRe(env, thread);
    await coldToHome(`pre-${key}`);
    await sleep(3_000);
    for (let rep = 0; rep <= REPS; rep++) {
      const from = cursor();
      const am = openLink(threadLink(thread));
      const shown = await waitFor(re, from, 30_000);
      add(rep === 0 ? `thread_open_first_${key}` : `thread_open_cached_${key}`, {
        rep,
        ...am,
        rowsMs: sinceStart(from, shown),
        seen: shown !== null,
      });
      if (rep === 0) screenshot(`thread-${key}`);
      await sleep(2_500);
      back();
      await sleep(2_000);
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
    const size = /(\d+)x(\d+)/.exec(shell("wm size")) ?? ["", "1440", "3120"];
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
      for (let swipe = 0; swipe < 12; swipe++) {
        // Finger moves down: the feed scrolls toward older messages.
        shell(`input swipe ${x} ${Math.round(height * 0.3)} ${x} ${Math.round(height * 0.75)} 250`);
        await sleep(450);
      }
      for (let swipe = 0; swipe < 6; swipe++) {
        shell(`input swipe ${x} ${Math.round(height * 0.75)} ${x} ${Math.round(height * 0.3)} 250`);
        await sleep(450);
      }
      await sleep(1_000);
      add("jank_scroll_rows3000", { rep, ...gfxSummary(`scroll-${rep}`) });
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
      const startedAt = Date.now();
      await control("/stream?ms=25&chunk=24&bytes=20000", "POST");
      await sleep(3_000);
      for (;;) {
        const status = await control("/stream-status");
        if (status.settled) break;
        if (Date.now() - startedAt > 120_000) {
          notes.push(`stream rep ${rep} did not settle in 120 s`);
          break;
        }
        await sleep(500);
      }
      const streamMs = Date.now() - startedAt;
      await sleep(1_500);
      add("jank_stream", { rep, streamMs, ...gfxSummary(`stream-${rep}`) });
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
      const am = launchLauncher();
      await sleep(2_000);
      add("resume_background_10s", { rep, ...am, samePid: before !== "" && before === pid() });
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
      });
      if (rep === 1) screenshot("resume-after-kill");
    }
  }

  collectHermesMarkers();
  results.finishedAt = new Date().toISOString();
  NodeFS.writeFileSync(NodePath.join(out, "raw.json"), JSON.stringify(results, null, 2));
}

/** perf-compose's headless-Hermes spike logs `T3PERF hermes-<event> <json>`; keep each as a sample. */
function collectHermesMarkers() {
  const re = /T3PERF (hermes-[\w-]+) (\{.*\})\s*$/;
  for (const line of lines) {
    const match = re.exec(line.text);
    if (!match) continue;
    let value: Record<string, unknown>;
    try {
      value = JSON.parse(match[2]!);
    } catch {
      value = { unparsed: match[2] };
    }
    (samples[match[1]!.replaceAll("-", "_")] ??= []).push(value);
  }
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
