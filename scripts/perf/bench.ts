#!/usr/bin/env node
// oxlint-disable effecttsgo/node-builtin-import, effecttsgo/global-timers, effecttsgo/global-date, effecttsgo/global-console, effecttsgo/global-fetch -- host-side benchmark driver: adb, ffmpeg and files, no Effect runtime.
/**
 * One benchmark chunk: one app on one device against env.ts's server. Start is the system's
 * ActivityTaskManager START line; end is visual complete from screenrecord frames (visual.ts).
 * Usage: scripts/perf/README.md.
 */
import * as NodeChildProcess from "node:child_process";
import * as NodeFS from "node:fs";
import * as NodePath from "node:path";

import { perfApp } from "./apps.ts";
import { ScrcpyRecorder, pushServer, type ScrcpyOptions } from "./scrcpy.ts";
import { analyzeRecording, type VisualResult } from "./visual.ts";

function arg(name: string, fallback?: string): string {
  const index = process.argv.indexOf(`--${name}`);
  const value = index >= 0 ? process.argv[index + 1] : undefined;
  if (value !== undefined) return value;
  if (fallback !== undefined) return fallback;
  throw new Error(`--${name} is required`);
}

const appName = arg("app");
const app = perfApp(appName);
const label = arg("label", appName);
const round = Number(arg("round", "1"));
const out = NodePath.resolve(arg("out"));
const serial = arg("serial", process.env.ANDROID_SERIAL ?? "");
const controlPort = Number(arg("control-port", "47732"));
const serverPort = Number(arg("server-port", "47731"));
const apkDir = arg("apk-dir", process.env.PERF_APK_DIR ?? "");
const coldReps = Number(arg("cold-reps", "10"));
const openReps = Number(arg("open-reps", "5"));
const only = arg("only", "").split(",").filter(Boolean);
const RECORD_SIZE = arg("record-size", "576x1264");
const recorderKind = arg("recorder", process.env.PERF_RECORDER ?? "screenrecord");
if (!["screenrecord", "scrcpy", "none"].includes(recorderKind))
  throw new Error(`--recorder must be screenrecord, scrcpy or none, got ${recorderKind}`);
const scrcpy: ScrcpyOptions | null =
  recorderKind === "scrcpy"
    ? {
        serial,
        serverJar: arg("scrcpy-server", process.env.PERF_SCRCPY_SERVER ?? ""),
        version: arg("scrcpy-version", process.env.PERF_SCRCPY_VERSION ?? "5.1"),
        maxSize: Number(RECORD_SIZE.split("x")[1]),
        bitRate: 6_000_000,
        port: Number(arg("scrcpy-port", "47790")),
      }
    : null;
if (scrcpy) pushServer(scrcpy);

NodeFS.mkdirSync(NodePath.join(out, "evidence"), { recursive: true });
const sleep = (ms: number) => new Promise<void>((resolve) => setTimeout(resolve, ms));
const runLog: string[] = [];
const log = (message: string) => {
  const line = `[bench ${label} r${round} ${new Date().toISOString()}] ${message}`;
  runLog.push(line);
  console.log(line);
};

function adb(args: ReadonlyArray<string>, timeoutMs = 180_000) {
  const result = NodeChildProcess.spawnSync("adb", [...(serial ? ["-s", serial] : []), ...args], {
    encoding: "utf8",
    timeout: timeoutMs,
    maxBuffer: 256 * 1024 * 1024,
  });
  return { status: result.status, stdout: result.stdout ?? "", stderr: result.stderr ?? "" };
}
const shell = (command: string, timeoutMs?: number) => adb(["shell", command], timeoutMs).stdout;

async function control(path: string, method = "GET"): Promise<any> {
  const response = await fetch(`http://127.0.0.1:${controlPort}${path}`, { method });
  if (!response.ok) throw new Error(`control ${path}: ${response.status} ${await response.text()}`);
  return response.json();
}

interface LogLine {
  readonly realtimeUs: number;
  readonly text: string;
}
const logLines: LogLine[] = [];
adb(["logcat", "-c"]);
const logcat = NodeChildProcess.spawn(
  "adb",
  [
    ...(serial ? ["-s", serial] : []),
    "logcat",
    "-v",
    "epoch",
    "-v",
    "usec",
    "-b",
    "main,system,events",
  ],
  { stdio: ["ignore", "pipe", "ignore"] },
);
const logcatFile = NodeFS.createWriteStream(NodePath.join(out, "logcat.txt"));
let pending = "";
logcat.stdout.on("data", (chunk: Buffer) => {
  logcatFile.write(chunk);
  pending += chunk.toString("utf8");
  const lines = pending.split("\n");
  pending = lines.pop() ?? "";
  for (const line of lines) {
    const match = /^\s*(\d+)\.(\d{6})\s+(.*)$/.exec(line);
    if (match)
      logLines.push({ realtimeUs: Number(match[1]) * 1e6 + Number(match[2]), text: match[3]! });
  }
});
const cursor = () => logLines.length;
async function waitForLog(pattern: RegExp, from: number, timeoutMs: number) {
  const deadline = Date.now() + timeoutMs;
  for (;;) {
    for (let index = from; index < logLines.length; index++)
      if (pattern.test(logLines[index]!.text)) return logLines[index]!;
    if (Date.now() > deadline) return null;
    await sleep(50);
  }
}
const startPattern = new RegExp(
  `ActivityTaskManager: START u0 .*${app.pkg.replaceAll(".", "\\.")}`,
);

let component = "";
const forceStop = () => shell(`am force-stop ${app.pkg}`);
const amStart = (args: string) => {
  const text = shell(`am start -W ${args}`);
  const total = /TotalTime:\s*(\d+)/.exec(text)?.[1];
  const wait = /WaitTime:\s*(\d+)/.exec(text)?.[1];
  const launchState = /LaunchState:\s*(\w+)/.exec(text)?.[1] ?? null;
  return {
    totalTimeMs: total ? Number(total) : null,
    waitTimeMs: wait ? Number(wait) : null,
    launchState,
  };
};
const launchApp = () => amStart(`-n ${component}`);
const openLink = (url: string) =>
  amStart(`-a android.intent.action.VIEW -d '${url.replaceAll("'", "%27")}' ${app.pkg}`);
const back = () => shell("input keyevent KEYCODE_BACK");

function screenshot(name: string) {
  const result = NodeChildProcess.spawnSync(
    "adb",
    [...(serial ? ["-s", serial] : []), "exec-out", "screencap", "-p"],
    { maxBuffer: 64 * 1024 * 1024, timeout: 30_000 },
  );
  if (result.stdout?.length)
    NodeFS.writeFileSync(NodePath.join(out, "evidence", `${name}.png`), result.stdout);
}

function textsOnScreen(): string[] | null {
  shell("uiautomator dump /data/local/tmp/perf-ui.xml >/dev/null 2>&1", 60_000);
  const xml = shell("cat /data/local/tmp/perf-ui.xml");
  if (!xml.includes("<hierarchy")) return null;
  const texts = [...xml.matchAll(/(?:text|content-desc)="([^"]+)"/g)].map((match) => match[1]!);
  return texts;
}
function contentCheck(expected: string): "pass" | "fail" | "unavailable" {
  const texts = textsOnScreen();
  if (texts === null) return "unavailable";
  return texts.some((text) => text.includes(expected)) ? "pass" : "fail";
}

function pssKb(): number | null {
  const text = shell(`dumpsys meminfo ${app.pkg}`);
  const summary = /TOTAL PSS:\s+(\d+)/.exec(text)?.[1] ?? /^\s*TOTAL\s+(\d+)/m.exec(text)?.[1];
  return summary ? Number(summary) : null;
}

interface FrameRow {
  readonly intendedVsync: number;
  readonly totalMs: number;
  readonly uiMs: number;
  readonly gpuMs: number | null;
}
function readFramestats(into: Map<number, FrameRow>) {
  const text = shell(`dumpsys gfxinfo ${app.pkg} framestats`);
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
function gfxAggregate() {
  const text = shell(`dumpsys gfxinfo ${app.pkg}`);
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
function frameSummary(rows: FrameRow[]) {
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

const [screenW, screenH] = (() => {
  const size = /(\d+)x(\d+)/.exec(shell("wm size").split("\n").at(-2) ?? shell("wm size"));
  return size ? [Number(size[1]), Number(size[2])] : [1264, 2780];
})();
const fling = (direction: "older" | "newer") => {
  const x = Math.round(screenW / 2);
  const [from, to] =
    direction === "older"
      ? [Math.round(screenH * 0.35), Math.round(screenH * 0.8)]
      : [Math.round(screenH * 0.8), Math.round(screenH * 0.35)];
  shell(`input swipe ${x} ${from} ${x} ${to} 90`);
};

interface Sample {
  readonly case: string;
  readonly rep: number;
  readonly ok: boolean;
  readonly reason?: string;
  readonly [key: string]: unknown;
}
const samples: Sample[] = [];
const references = new Map<string, Buffer>();
const add = (sample: Sample) => {
  samples.push(sample);
  NodeFS.appendFileSync(
    NodePath.join(out, "samples.jsonl"),
    `${JSON.stringify({ label, round, ...sample })}\n`,
  );
  log(
    `${sample.case}#${sample.rep} ${sample.ok ? "ok" : `FAILED (${sample.reason})`} vc=${String(sample.visualCompleteMs)} first=${String(sample.firstMatchMs)} am=${String(sample.amTotalTimeMs)}`,
  );
};

/** Records the screen while `action` runs; returns visual-complete timing relative to its START line. */
async function timedRun(
  caseName: string,
  rep: number,
  seconds: number,
  action: () => ReturnType<typeof amStart>,
  extra: () => Record<string, unknown> = () => ({}),
): Promise<Sample> {
  const local = NodePath.join(out, "video", `${caseName}-${rep}.mp4`);
  NodeFS.mkdirSync(NodePath.dirname(local), { recursive: true });
  let finish: () => Promise<ReadonlyArray<number> | null>;
  if (recorderKind === "none") {
    finish = async () => {
      await sleep(seconds * 1000);
      return null;
    };
  } else if (scrcpy) {
    const recorder = await ScrcpyRecorder.start(scrcpy, local.replace(/\.mp4$/, ".h264"));
    await recorder.firstFrameSeen;
    const stopAt = Date.now() + seconds * 1000;
    finish = async () => {
      await sleep(Math.max(0, stopAt - Date.now()));
      const recording = await recorder.stop();
      ScrcpyRecorder.toMp4(recording.h264Path, local);
      return recording.realtimeUs;
    };
  } else {
    const remote = "/data/local/tmp/perf-rec.mp4";
    shell(`rm -f ${remote}`);
    const recorder = NodeChildProcess.spawn(
      "adb",
      [
        ...(serial ? ["-s", serial] : []),
        "shell",
        `screenrecord --time-limit ${seconds} --size ${RECORD_SIZE} --bit-rate 6000000 ${remote}`,
      ],
      { stdio: "ignore" },
    );
    const recorded = new Promise<void>((resolve) => recorder.on("exit", () => resolve()));
    finish = async () => {
      await recorded;
      adb(["pull", remote, local]);
      return null;
    };
  }
  await sleep(800);
  const from = cursor();
  const am = action();
  const start = await waitForLog(startPattern, from, 5_000);
  const frameClock = await finish();
  const base = {
    case: caseName,
    rep,
    amTotalTimeMs: am.totalTimeMs,
    amWaitTimeMs: am.waitTimeMs,
    launchState: am.launchState,
  };
  if (!start) return { ...base, ok: false, reason: "no ActivityTaskManager START line" };
  if (recorderKind === "none") return { ...base, ok: true, recorder: "none", ...extra() };
  let visual: VisualResult;
  try {
    visual = analyzeRecording(local, start.realtimeUs, seconds * 1000, frameClock ?? undefined);
  } catch (error) {
    return { ...base, ok: false, reason: `recording analysis failed: ${String(error)}` };
  }
  const reference = references.get(caseName);
  const saveFinal = (suffix: string) =>
    NodeChildProcess.spawnSync("ffmpeg", [
      "-v",
      "error",
      "-y",
      "-sseof",
      "-0.05",
      "-i",
      local,
      "-frames:v",
      "1",
      NodePath.join(out, "evidence", `${caseName}-${rep}-${suffix}.png`),
    ]);
  const matchesReference = reference ? visual.compareFinal(reference) : 0;
  if (!reference && visual.settled) references.set(caseName, visual.finalFrame);
  const failed = !visual.settled || matchesReference > 0.03;
  if (failed) saveFinal("final-failed");
  if (rep > 1 && !failed) NodeFS.rmSync(local, { force: true });
  const { finalFrame: _finalFrame, compareFinal: _compare, timeline, ...timing } = visual;
  NodeFS.appendFileSync(
    NodePath.join(out, "timelines.jsonl"),
    `${JSON.stringify({ label, round, case: caseName, rep, timeline })}\n`,
  );
  const sample = { ...base, ...timing, referenceDiff: matchesReference, ...extra() };
  if (!visual.settled)
    return { ...sample, ok: false, reason: "screen still changing at end of recording" };
  if (matchesReference > 0.03)
    return {
      ...sample,
      ok: false,
      reason: `settled screen differs from rep 1 (${(matchesReference * 100).toFixed(1)}% pixels)`,
    };
  return { ...sample, ok: true };
}

const restoreSettings: Array<() => void> = [];
for (const signal of ["SIGINT", "SIGTERM", "SIGHUP"] as const)
  process.once(signal, () => {
    try {
      forceStop();
      for (const restore of restoreSettings) restore();
      adb(["reverse", "--remove", `tcp:${serverPort}`]);
    } catch {}
    process.exit(130);
  });
function prepareDevice() {
  const timeout = shell("settings get system screen_off_timeout").trim();
  const hideErrors = shell("settings get global hide_error_dialogs").trim();
  const peak = shell("settings get system peak_refresh_rate").trim();
  const min = shell("settings get system min_refresh_rate").trim();
  const restoreSetting = (name: string, value: string) =>
    value === "null"
      ? shell(`settings delete system ${name}`)
      : shell(`settings put system ${name} ${value}`);
  restoreSettings.push(
    () => restoreSetting("peak_refresh_rate", peak),
    () => restoreSetting("min_refresh_rate", min),
  );
  const maxRate = Math.max(
    ...[...shell("dumpsys display").matchAll(/supportedRefreshRates \[([^\]]*)\]/g)].flatMap(
      (match) => match[1]!.split(",").map(Number),
    ),
  );
  if (Number.isFinite(maxRate)) {
    shell(`settings put system peak_refresh_rate ${maxRate}`);
    shell(`settings put system min_refresh_rate ${maxRate}`);
  }
  restoreSettings.push(
    () => shell(`settings put system screen_off_timeout ${timeout}`),
    () =>
      hideErrors === "null"
        ? shell("settings delete global hide_error_dialogs")
        : shell(`settings put global hide_error_dialogs ${hideErrors}`),
    () => shell("svc power stayon false"),
  );
  shell("settings put system screen_off_timeout 2147483647");
  shell("svc power stayon true");
  shell("input keyevent KEYCODE_WAKEUP");
  shell("wm dismiss-keyguard");
  shell("settings put global hide_error_dialogs 1");
  adb(["reverse", `tcp:${serverPort}`, `tcp:${serverPort}`]);
}

function install() {
  const apk = NodePath.isAbsolute(app.apk) ? app.apk : NodePath.join(apkDir, app.apk);
  if (!NodeFS.existsSync(apk)) throw new Error(`no APK at ${apk}`);
  const installer = /installerPackageName=(\S+)/.exec(
    shell(`dumpsys package ${app.pkg} | grep -m1 installerPackageName`),
  )?.[1];
  const ownInstall =
    installer === undefined || installer === "null" || installer === "com.android.shell";
  if (!ownInstall && process.env.PERF_REPLACE_INSTALLED !== "1")
    throw new Error(
      `${app.pkg} is installed by ${installer}; uninstalling it would delete its data. Set PERF_REPLACE_INSTALLED=1 to allow.`,
    );
  adb(["uninstall", app.pkg]);
  const started = Date.now();
  const installed = adb(["install", "-r", "-g", apk], 600_000);
  if (installed.status !== 0)
    throw new Error(`install failed: ${installed.stderr}${installed.stdout}`);
  const installMs = Date.now() - started;
  const compileStarted = Date.now();
  const compiled = shell(`cmd package compile -m speed -f ${app.pkg}`, 900_000).trim();
  const compileMs = Date.now() - compileStarted;
  const dexopt = shell(`dumpsys package dexopt | grep -A3 '\\[${app.pkg}\\]'`).trim();
  component = shell(
    `cmd package resolve-activity --brief -c android.intent.category.LAUNCHER ${app.pkg}`,
  )
    .trim()
    .split("\n")
    .at(-1)!
    .trim();
  log(
    `installed ${apk} in ${installMs} ms; compile speed: ${compiled} (${compileMs} ms); ${component}`,
  );
  return {
    apk,
    apkBytes: NodeFS.statSync(apk).size,
    installMs,
    compile: compiled,
    compileMs,
    dexopt,
    component,
  };
}

async function pair(tag: string) {
  shell(`pm clear ${app.pkg}`);
  shell(`pm grant ${app.pkg} android.permission.POST_NOTIFICATIONS`);
  const { url } = await control("/pairing", "POST");
  openLink(app.pairLink(url));
  await sleep(12_000);
  screenshot(`pair-${tag}`);
  forceStop();
  await sleep(1_000);
  launchApp();
  await sleep(10_000);
  const listCheck = contentCheck("Short chat with tools");
  screenshot(`synced-${tag}`);
  log(`paired (${tag}); list content check: ${listCheck}`);
  if (listCheck !== "pass")
    throw new Error(`paired (${tag}) but the thread list is not on screen (${listCheck})`);
  return listCheck;
}

const wants = (name: string) => only.length === 0 || only.includes(name);

async function main() {
  const info = await control("/info");
  const meta: Record<string, unknown> = {
    label,
    app: appName,
    pkg: app.pkg,
    round,
    startedAt: new Date().toISOString(),
    hostLoad: NodeChildProcess.execSync("uptime").toString().trim(),
    device: {
      model: shell("getprop ro.product.model").trim(),
      sdk: shell("getprop ro.build.version.sdk").trim(),
      abi: shell("getprop ro.product.cpu.abi").trim(),
      wmSize: shell("wm size").trim(),
      wmDensity: shell("wm density").trim(),
      gles: shell("getprop ro.hardware.egl").trim(),
      cores: shell("nproc").trim(),
      memKb: /MemTotal:\s*(\d+)/.exec(shell("cat /proc/meminfo"))?.[1] ?? null,
    },
    server: info,
  };
  prepareDevice();
  await sleep(1_000);
  meta.displayRates = [
    ...new Set(
      [...shell("dumpsys display").matchAll(/(renderFrameRate|vsyncRate)[ =]([\d.]+)/g)].map(
        (match) => `${match[1]} ${Number(match[2]).toFixed(0)}`,
      ),
    ),
  ];
  meta.install = install();
  const threads = info.threads as Record<string, string>;
  const env = info.environmentId as string;
  const link = (key: string) => app.threadLink(env, threads[key]!);
  meta.pairCheck = await pair("initial");

  if (wants("cold")) {
    meta.pssIdleKb = [];
    for (let rep = 1; rep <= coldReps; rep++) {
      forceStop();
      await sleep(2_000);
      const sample = await timedRun("cold_list", rep, 10, launchApp);
      add(sample);
      if (rep === 1) screenshot("cold_list");
      if (rep <= 3) {
        await sleep(3_000);
        (meta.pssIdleKb as Array<number | null>).push(pssKb());
      }
    }
  }

  if (wants("live")) {
    for (let rep = 1; rep <= openReps; rep++) {
      forceStop();
      const live = await control("/live", "POST");
      await sleep(1_500);
      const sample = await timedRun(`cold_live`, rep, 12, launchApp);
      references.delete("cold_live");
      const check = contentCheck(live.title as string);
      add(
        check === "fail"
          ? { ...sample, ok: false, reason: `"${live.title}" not on screen`, contentCheck: check }
          : { ...sample, contentCheck: check },
      );
      if (rep === 1) screenshot("cold_live");
    }
  }

  const openKeys = ["short", "rows400", "rows3000"] as const;
  const openWindow = { short: 6, rows400: 7, rows3000: 9 } as const;
  if (wants("first")) {
    for (let rep = 1; rep <= openReps; rep++) {
      if (rep > 1) await pair(`first-${rep}`);
      for (const key of openKeys) {
        const sample = await timedRun(`open_first_${key}`, rep, openWindow[key], () =>
          openLink(link(key)),
        );
        add(sample);
        if (rep === 1) screenshot(`open_${key}`);
        back();
        await sleep(2_000);
      }
    }
  }

  if (wants("cached")) {
    launchApp();
    await sleep(5_000);
    for (const key of openKeys) {
      openLink(link(key));
      await sleep(4_000);
      back();
      await sleep(2_000);
      for (let rep = 1; rep <= openReps; rep++) {
        add(await timedRun(`open_cached_${key}`, rep, openWindow[key], () => openLink(link(key))));
        back();
        await sleep(2_000);
      }
    }
  }

  if (wants("killed")) {
    for (const key of openKeys) {
      for (let rep = 1; rep <= openReps; rep++) {
        forceStop();
        await sleep(2_000);
        add(
          await timedRun(`open_killed_${key}`, rep, openWindow[key] + 5, () => openLink(link(key))),
        );
      }
    }
    meta.pss3000Kb = pssKb();
  }

  if (wants("fling")) {
    forceStop();
    await sleep(1_000);
    openLink(link("rows3000"));
    await sleep(8_000);
    meta.pssAfter3000Kb = pssKb();
    shell(`dumpsys gfxinfo ${app.pkg} reset`);
    const rows = new Map<number, FrameRow>();
    for (let index = 0; index < 16; index++) {
      fling(index < 10 ? "older" : "newer");
      readFramestats(rows);
      await sleep(350);
      readFramestats(rows);
    }
    await sleep(1_500);
    readFramestats(rows);
    add({
      case: "fling_3000",
      rep: 1,
      ok: rows.size > 0,
      ...(rows.size ? {} : { reason: "no framestats rows" }),
      aggregate: gfxAggregate(),
      perFrame: frameSummary([...rows.values()]),
    });
    screenshot("fling_3000");
  }

  if (wants("stream")) {
    forceStop();
    await sleep(1_000);
    openLink(link("stream"));
    await sleep(6_000);
    shell(`dumpsys gfxinfo ${app.pkg} reset`);
    const rows = new Map<number, FrameRow>();
    await control("/stream?bytes=20000&ms=25&chunk=24", "POST");
    const started = Date.now();
    let index = 0;
    let screenshotTaken = false;
    while (Date.now() - started < 60_000) {
      fling(index % 2 === 0 ? "older" : "newer");
      index++;
      readFramestats(rows);
      await sleep(500);
      readFramestats(rows);
      if (!screenshotTaken && Date.now() - started > 8_000) {
        screenshot("streaming");
        screenshotTaken = true;
      }
      const status = await control("/stream-status");
      if (status.settled) break;
    }
    const streamMs = Date.now() - started;
    await sleep(1_500);
    readFramestats(rows);
    meta.pssAfterStreamKb = pssKb();
    add({
      case: "stream_fling",
      rep: 1,
      ok: rows.size > 0,
      ...(rows.size ? {} : { reason: "no framestats rows" }),
      streamMs,
      flings: index,
      aggregate: gfxAggregate(),
      perFrame: frameSummary([...rows.values()]),
    });
    screenshot("stream_done");
  }

  meta.finishedAt = new Date().toISOString();
  meta.hostLoadEnd = NodeChildProcess.execSync("uptime").toString().trim();
  NodeFS.writeFileSync(NodePath.join(out, "meta.json"), JSON.stringify(meta, null, 2));
}

main()
  .catch((error) => {
    log(`ERROR ${error instanceof Error ? (error.stack ?? error.message) : String(error)}`);
    NodeFS.writeFileSync(
      NodePath.join(out, "error.txt"),
      String(error instanceof Error ? error.stack : error),
    );
    process.exitCode = 1;
  })
  .finally(() => {
    try {
      forceStop();
      for (const restore of restoreSettings) restore();
      adb(["reverse", "--remove", `tcp:${serverPort}`]);
    } catch {}
    NodeFS.writeFileSync(NodePath.join(out, "run.log"), runLog.join("\n"));
    logcat.kill();
    logcatFile.end();
  });
