#!/usr/bin/env node
// oxlint-disable effecttsgo/node-builtin-import, effecttsgo/global-timers, effecttsgo/global-date, effecttsgo/global-console, effecttsgo/global-fetch -- host-side benchmark driver: adb, server subprocesses and files, no Effect runtime.
/**
 * The unattended half hour on a phone against the large invented host. Every case is written down
 * as it ends, so a run that lost its cable goes on where it was, and the same command resumes one
 * that was stopped. Usage and cases: scripts/perf/README.md.
 */
import * as NodeChildProcess from "node:child_process";
import * as NodeCrypto from "node:crypto";
import * as NodeFS from "node:fs";
import * as NodePath from "node:path";

import { buildDexMetadataForApk } from "./apk-profile.ts";
import { perfApp } from "./apps.ts";
import {
  listFrames,
  listTimeToCurrent,
  markName,
  threadFrames,
  threadTimeToCurrent,
  type ListTruth,
  type TimeToCurrent,
} from "./current.ts";
import { arg } from "./env.ts";
import { RICH_REPLIES } from "./fixtures.ts";
import { frameSummary, parseFramestats, parseGfxinfo, type FrameRow } from "./frames.ts";
import type { HostMessage } from "./large-host.ts";
import { CableGone, Phone } from "./phone.ts";

const HERE = import.meta.dirname;
const out = NodePath.resolve(arg("out"));
const serial = arg("serial");
const apk = NodePath.resolve(arg("apk"));
const userApk = arg("user-apk", "");
const largeDir = NodePath.resolve(arg("large-dir"));
const smallDir = NodePath.resolve(arg("small-dir"));
const scrcpyServer = arg("scrcpy-server", "");
const rehearsal = process.argv.includes("--rehearsal");
const only = arg("only", "").split(",").filter(Boolean);
const PORT = Number(arg("port", "47731"));
const SLOW_PORT = PORT + 2;
const CONTROL_PORT = PORT + 1;
const CABLE_PATIENCE_MS = (rehearsal ? 4 : 20) * 60_000;
const COMPARABLE_LIMIT_MS = 15 * 60_000;
const stopAfterMs = Number(arg("stop-after", "Infinity")) * 60_000;

NodeFS.mkdirSync(NodePath.join(out, "traces"), { recursive: true });
const app = perfApp("native");
const phone = new Phone(serial, app.pkg, out);
const sleep = (ms: number) => new Promise<void>((resolve) => setTimeout(resolve, ms));
const started = Date.now();
const log = (text: string) => {
  const line = `[${((Date.now() - started) / 60_000).toFixed(1)} min] ${text}`;
  console.log(line);
  NodeFS.appendFileSync(NodePath.join(out, "run.log"), `${line}\n`);
};

const RESULTS = NodePath.join(out, "cases.jsonl");
interface Result {
  readonly case: string;
  readonly rep: number;
  readonly ok: boolean;
  readonly reason?: string;
  readonly [key: string]: unknown;
}
const results: Result[] = NodeFS.existsSync(RESULTS)
  ? NodeFS.readFileSync(RESULTS, "utf8")
      .split("\n")
      .filter(Boolean)
      .map((line) => JSON.parse(line) as Result)
  : [];
const done = (name: string, rep: number) =>
  results.some((result) => result.case === name && result.rep === rep);
const keep = (result: Result) => {
  results.push(result);
  NodeFS.appendFileSync(RESULTS, `${JSON.stringify(result)}\n`);
  const { case: name, rep, ok, reason, ...rest } = result;
  log(`${name} #${rep} ${ok ? "ok" : `FAILED: ${reason}`} ${JSON.stringify(rest).slice(0, 220)}`);
};

async function control<T>(path: string, method = "POST"): Promise<T> {
  const response = await fetch(`http://127.0.0.1:${CONTROL_PORT}${path}`, { method });
  if (!response.ok) throw new Error(`${path}: ${await response.text()}`);
  return (await response.json()) as T;
}

interface HostInfo {
  readonly fixture: { readonly threads: number; readonly events: number; readonly bytes: number };
  readonly threads: Record<string, string>;
  readonly main: { readonly environmentId: string };
}
interface ThreadNow {
  readonly sequence: number;
  readonly messages: ReadonlyArray<HostMessage>;
}
type Work = ListTruth & { readonly events: number; readonly threads: number };

const threadNow = (id: string) => control<ThreadNow>(`/thread?id=${encodeURIComponent(id)}`, "GET");

let host: { readonly stop: () => Promise<void>; readonly info: HostInfo } | null = null;
async function startLargeHost() {
  if (host) return host;
  const server = NodeChildProcess.spawn(
    "node",
    [
      NodePath.join(HERE, "large-host.ts"),
      "run",
      "--base-dir",
      largeDir,
      "--port",
      String(PORT),
      "--slow-port",
      String(SLOW_PORT),
      "--control-port",
      String(CONTROL_PORT),
    ],
    { stdio: ["ignore", NodeFS.openSync(NodePath.join(out, "host.log"), "a"), "inherit"] },
  );
  const deadline = Date.now() + 120_000;
  for (;;) {
    const info = await control<HostInfo>("/info", "GET").catch(() => null);
    if (info) {
      const stop = async () => {
        await control("/quit").catch(() => server.kill("SIGTERM"));
        host = null;
      };
      return (host = { info, stop });
    }
    if (server.exitCode !== null || Date.now() > deadline)
      throw new Error(`the large host did not start; see ${out}/host.log`);
    await sleep(500);
  }
}

const startedPattern = new RegExp(
  `ActivityTaskManager: START u0 .*${app.pkg.replaceAll(".", "\\.")}`,
);
const mark = (name: string) => new RegExp(`T3Perf\\s*: ${name}`);

async function onScreen(name: string, from: number, timeoutMs = 20_000) {
  const line = await phone.waitFor(mark(name), from, timeoutMs);
  if (!line) throw new Error(`the app never logged ${name}`);
  return line;
}

async function pair(which: "main" | "slow") {
  const from = phone.lines.length;
  const { url } = await control<{ url: string }>(`/pairing?host=${which}`);
  phone.open(app.pairLink(url));
  await onScreen("socket_open", from, 30_000);
  await onScreen("list_rows .*threads=\\w", from, 60_000);
  await sleep(2_000);
}

let paired = false;
async function pairedWithLargeHost() {
  const { info } = await startLargeHost();
  if (!paired) {
    if (!measuredBuildIsOn()) install(true);
    phone.shell(`pm clear ${app.pkg}`);
    phone.shell(`pm grant ${app.pkg} android.permission.POST_NOTIFICATIONS`);
    await pair("main");
    paired = true;
  }
  return info;
}

/** Some systems refuse the profile file; the app's own receiver then installs the one inside the APK. */
function installedWith(profile: string) {
  try {
    phone.adb(["install-multiple", "-r", "-g", apk, profile], 300_000);
    return true;
  } catch (error) {
    if (error instanceof CableGone) throw error;
    return false;
  }
}

function install(compile: boolean) {
  const installer = /installerPackageName=(\S+)/.exec(
    phone.shell(`dumpsys package ${app.pkg} | grep -m1 installerPackageName`),
  )?.[1];
  if (installer && !["null", "com.android.shell"].includes(installer))
    throw new Error(`${app.pkg} was installed by ${installer}; not replacing it`);
  if (phone.shell(`pm path ${app.pkg}`)) phone.adb(["uninstall", app.pkg]);
  const profile = compile ? buildDexMetadataForApk(apk, NodePath.join(out, "dm")) : null;
  const withProfile = profile !== null && installedWith(profile);
  if (!withProfile) phone.adb(["install", "-r", "-g", apk], 300_000);
  if (profile && !withProfile)
    phone.shell(
      `am broadcast -a androidx.profileinstaller.action.INSTALL_PROFILE ${app.pkg}/androidx.profileinstaller.ProfileInstallReceiver`,
    );
  if (compile) phone.shell(`cmd package compile -m speed-profile -f ${app.pkg}`, 300_000);
  phone.findComponent();
  paired = false;
}

/** A finished run leaves the normal build on the phone, and that one has no marks. */
function measuredBuildIsOn() {
  const path = phone.shell(`pm path ${app.pkg}`).split("\n")[0]!.replace("package:", "");
  const here = NodeCrypto.createHash("md5").update(NodeFS.readFileSync(apk)).digest("hex");
  return path !== "" && phone.shell(`md5sum '${path}'`).startsWith(here);
}

const compiledAs = () =>
  /\[status=([^\]]+)\][^\n]*?(?:\[reason=([^\]]+)\])?/
    .exec(phone.shell(`dumpsys package dexopt | grep -A6 '\\[${app.pkg}\\]'`))
    ?.slice(1)
    .filter(Boolean)
    .join(", ") ?? "unknown";

const totalTime = (text: string) => Number(/TotalTime:\s*(\d+)/.exec(text)?.[1] ?? Number.NaN);
const threadLink = (info: HostInfo, id: string) => app.threadLink(info.main.environmentId, id);

/** The row's place is read once; the thread the agent works in is always the newest one. */
async function placeOf(title: string) {
  for (let attempt = 0; attempt < 5; attempt++) {
    const place = phone.find(title);
    if (place) return place;
    await sleep(1_000);
  }
  throw new Error(`"${title}" is not on the screen`);
}

async function waitUntilCurrent(
  threadId: string,
  from: number,
  startUs: number,
  atStart: ReadonlyArray<HostMessage>,
): Promise<TimeToCurrent> {
  const deadline = Date.now() + 25_000;
  const judge = (atEnd: ReadonlyArray<HostMessage>) =>
    threadTimeToCurrent(threadFrames(phone.lines.slice(from), threadId), startUs, atStart, atEnd);
  while (judge(atStart).currentMs === null && Date.now() < deadline) await sleep(50);
  await sleep(1_500);
  await control(`/settled?id=${encodeURIComponent(threadId)}`);
  return judge((await threadNow(threadId)).messages);
}

async function waitUntilListed(from: number, startUs: number, truth: ListTruth) {
  const deadline = Date.now() + 25_000;
  const judge = () => listTimeToCurrent(listFrames(phone.lines.slice(from)), startUs, truth);
  while (judge().currentMs === null && Date.now() < deadline) await sleep(50);
  await sleep(1_000);
  return judge();
}

const wireSince = (from: number, startUs: number) => {
  const after = phone.lines.slice(from).filter((line) => line.atUs >= startUs);
  const at = (name: string) => {
    const line = after.find((each) => mark(name).test(each.text));
    return line ? Math.round((line.atUs - startUs) / 1000) : null;
  };
  return {
    dialedMs: at("socket_dial"),
    openMs: at("socket_open"),
    subscribedMs: at("subscribe_sent thread"),
    answeredMs: at("first_answer thread"),
  };
};

async function agentThreadOpen(info: HostInfo) {
  phone.stop();
  const from = phone.lines.length;
  const id = info.threads.agent!;
  phone.open(threadLink(info, id));
  await onScreen(`thread_rows thread=${id} .*status=Current`, from, 30_000);
  await sleep(500);
  return id;
}

interface Away {
  readonly seconds: number;
  readonly events: number;
  readonly threads?: number;
  readonly before?: () => Promise<unknown>;
  readonly whileAway?: () => Promise<unknown>;
}

async function returnToThread(name: string, rep: number, away: Away) {
  const info = await pairedWithLargeHost();
  const id = await agentThreadOpen(info);
  await away.before?.();
  phone.home();
  const left = phone.lines.length;
  await sleep(700);
  const work = await control<Work>(`/work?events=${away.events}&threads=${away.threads ?? 1}`);
  await away.whileAway?.();
  await sleep(Math.max(0, away.seconds * 1000 - 700));
  const atStart = (await threadNow(id)).messages;
  const from = phone.lines.length;
  phone.launch();
  const start = await phone.waitFor(startedPattern, from, 5_000);
  if (!start) throw new Error("no START line");
  const time = await waitUntilCurrent(id, from, start.atUs, atStart);
  const awayLines = phone.lines.slice(left, from);
  keep({
    case: name,
    rep,
    ...time,
    events: work.events,
    awaySeconds: away.seconds,
    frozen: awayLines.some((line) => line.text.includes("am_freeze")),
    socketClosedWhileAway: awayLines.some((line) => mark("socket_closed").test(line.text)),
    ...wireSince(from, start.atUs),
  });
}

async function openChanged(rep: number) {
  const info = await pairedWithLargeHost();
  const id = info.threads.agent!;
  phone.stop();
  let from = phone.lines.length;
  phone.launch();
  await onScreen("marker_in list", from);
  const work = await control<Work>("/work?events=52");
  await onScreen("list_rows", from);
  await sleep(1_000);
  const place = await placeOf(work.renamed.title);
  const atStart = (await threadNow(id)).messages;
  from = phone.lines.length;
  phone.shell(`input tap ${place.x} ${place.y}`);
  const touch = await onScreen(`touch_down thread=${id}`, from, 5_000);
  const time = await waitUntilCurrent(id, from, touch.atUs, atStart);
  const first = threadFrames(phone.lines.slice(from), id)[0];
  keep({
    case: "tap_changed_thread",
    rep,
    ...time,
    events: work.events,
    firstPixelsMs: first ? Math.round((first.atUs - touch.atUs) / 100) / 10 : null,
    ...wireSince(from, touch.atUs),
  });
}

async function afterADay(rep: number) {
  const info = await pairedWithLargeHost();
  phone.stop();
  const work = await control<Work>("/work?events=2400&threads=100");
  const from = phone.lines.length;
  phone.launch();
  const start = await phone.waitFor(startedPattern, from, 5_000);
  if (!start) throw new Error("no START line");
  const time = await waitUntilListed(from, start.atUs, work);
  keep({ case: "cold_after_a_day_list", rep, ...time, events: work.events, threads: work.threads });
  const atStart = (await threadNow(info.threads.agent!)).messages;
  const tapped = phone.lines.length;
  phone.open(threadLink(info, info.threads.agent!));
  const opened = await phone.waitFor(startedPattern, tapped, 5_000);
  keep({
    case: "cold_after_a_day_thread",
    rep,
    ...(await waitUntilCurrent(info.threads.agent!, tapped, opened!.atUs, atStart)),
  });
}

async function returnToList(rep: number) {
  const info = await pairedWithLargeHost();
  await agentThreadOpen(info);
  phone.back();
  await sleep(1_000);
  phone.home();
  await sleep(700);
  const work = await control<Work>("/work?events=634&threads=10");
  await sleep(14_000);
  const from = phone.lines.length;
  phone.launch();
  const start = await phone.waitFor(startedPattern, from, 5_000);
  if (!start) throw new Error("no START line");
  keep({
    case: "return_to_list_10_changed",
    rep,
    ...(await waitUntilListed(from, start.atUs, work)),
    events: work.events,
  });
}

async function hostRestart(rep: number) {
  const info = await pairedWithLargeHost();
  const id = await agentThreadOpen(info);
  const from = phone.lines.length;
  await control("/restart?down=8000");
  const backUs = Date.now() * 1000 + phone.clock.offsetUs;
  await control<Work>("/work?events=20");
  const atStart = (await threadNow(id)).messages;
  keep({ case: "host_restarted", rep, ...(await waitUntilCurrent(id, from, backUs, atStart)) });
}

async function networkChanged(rep: number) {
  const info = await pairedWithLargeHost();
  const id = await agentThreadOpen(info);
  phone.shell("setsid nohup sh -c 'svc wifi disable; sleep 4; svc wifi enable' >/dev/null 2>&1 &");
  await sleep(1_500);
  await control("/network?silence=1");
  await control<Work>("/work?events=52");
  const from = phone.lines.length;
  const deadline = Date.now() + 20_000;
  while (
    !/Wi-Fi is connected|mWifiInfo.*COMPLETED/.test(
      phone.shell("cmd wifi status; dumpsys wifi | grep -m1 mWifiInfo"),
    ) &&
    Date.now() < deadline
  )
    await sleep(250);
  const backUs = Date.now() * 1000 + phone.clock.offsetUs;
  const atStart = (await threadNow(id)).messages;
  keep({ case: "network_changed", rep, ...(await waitUntilCurrent(id, from, backUs, atStart)) });
}

/** Each step of a working agent is a message the host stored at a known time. */
async function hostToPhone(rep: number) {
  const info = await pairedWithLargeHost();
  const id = await agentThreadOpen(info);
  const from = phone.lines.length;
  const steps = rehearsal ? 12 : 40;
  const { sequence } = await control<{ sequence: number }>(`/agent?steps=${steps}&gap=350`);
  await sleep(steps * 370 + 500);
  await control(`/settled?id=${id}`);
  await sleep(1_500);
  const events = await control<ReadonlyArray<{ at: string; id: string; length: number }>>(
    `/message-events?id=${id}&after=${sequence}`,
    "GET",
  );
  const frames = threadFrames(phone.lines.slice(from), id);
  const first = new Map<string, { at: string; length: number }>();
  for (const event of events) first.set(event.id, first.get(event.id) ?? event);
  const delays: number[] = [];
  let unseen = 0;
  for (const [message, event] of first) {
    const frame = frames.find((each) => (each.shown.get(markName(message)) ?? -1) >= event.length);
    if (!frame) unseen++;
    else delays.push((frame.atUs - (Date.parse(event.at) * 1000 + phone.clock.offsetUs)) / 1000);
  }
  const final = threadTimeToCurrent(frames, 0, [], (await threadNow(id)).messages);
  const sorted = delays.sort((left, right) => left - right);
  const at = (share: number) =>
    Math.round(sorted[Math.min(sorted.length - 1, Math.floor(share * sorted.length))]!);
  keep({
    case: "host_event_to_screen",
    rep,
    ok: final.ok && sorted.length > 0,
    ...(final.ok
      ? sorted.length
        ? {}
        : { reason: "no step was ever seen" }
      : { reason: final.reason! }),
    steps: first.size,
    unseen,
    medianMs: sorted.length ? at(0.5) : null,
    p90Ms: sorted.length ? at(0.9) : null,
    worstMs: sorted.length ? at(1) : null,
    clockErrorMs: phone.clock.errorUs / 1000,
  });
}

const TRACE = "/data/misc/perfetto-traces/perf-hour.pftrace";
const traceConfig = (seconds: number) => `
buffers { size_kb: 131072 fill_policy: RING_BUFFER }
data_sources { config { name: "linux.ftrace" ftrace_config {
  ftrace_events: "sched/sched_switch" ftrace_events: "sched/sched_waking" ftrace_events: "power/cpu_frequency"
  atrace_categories: "gfx" atrace_categories: "view" atrace_categories: "am" atrace_categories: "wm"
  atrace_categories: "input" atrace_categories: "dalvik" atrace_apps: "${app.pkg}" } } }
data_sources { config { name: "android.surfaceflinger.frametimeline" } }
data_sources { config { name: "linux.process_stats" process_stats_config { scan_all_processes_on_start: true } } }
duration_ms: ${seconds * 1000}
`;

async function traced<T>(name: string, seconds: number, body: () => Promise<T>): Promise<T> {
  const file = NodePath.join(out, "traces", `${name}.pftrace`);
  const recorder = NodeChildProcess.spawn(
    "adb",
    ["-s", serial, "shell", `perfetto -c - --txt -o ${TRACE}`],
    { stdio: ["pipe", "ignore", "pipe"] },
  );
  let problem = "";
  recorder.stderr.on("data", (chunk: Buffer) => (problem += chunk.toString()));
  const recorded = new Promise<void>((resolve) => recorder.once("exit", () => resolve()));
  recorder.stdin.end(traceConfig(seconds));
  await sleep(1_000);
  const value = await body();
  await recorded;
  if (recorder.exitCode === 0) {
    NodeFS.writeFileSync(
      file,
      NodeChildProcess.execFileSync("adb", ["-s", serial, "exec-out", "cat", TRACE], {
        maxBuffer: 1024 * 1024 * 1024,
      }),
    );
    phone.shell(`rm -f ${TRACE}`);
  } else log(`no trace for ${name}: ${problem.trim().split("\n").at(-1)}`);
  return value;
}

function fling(direction: "older" | "newer") {
  const { width, height } = phone.size();
  const [from, to] = direction === "older" ? [0.35, 0.8] : [0.8, 0.35];
  phone.shell(
    `input swipe ${Math.round(width / 2)} ${Math.round(height * from)} ${Math.round(width / 2)} ${Math.round(height * to)} 90`,
  );
}

async function framesWhile(body: (read: () => void) => Promise<void>) {
  const rows = new Map<number, FrameRow>();
  const read = () => parseFramestats(phone.shell(`dumpsys gfxinfo ${app.pkg} framestats`), rows);
  phone.shell(`dumpsys gfxinfo ${app.pkg} reset`);
  await body(read);
  await sleep(700);
  read();
  return {
    ...frameSummary([...rows.values()]),
    aggregate: parseGfxinfo(phone.shell(`dumpsys gfxinfo ${app.pkg}`)),
  };
}

const warmth = () => ({
  memoryMb: Math.round(
    Number(/TOTAL PSS:\s+(\d+)/.exec(phone.shell(`dumpsys meminfo ${app.pkg}`))?.[1] ?? 0) / 1024,
  ),
  batteryC: Number(/temperature: (\d+)/.exec(phone.shell("dumpsys battery"))?.[1] ?? 0) / 10,
  thermal: Number(/Thermal Status: (\d+)/.exec(phone.shell("dumpsys thermalservice"))?.[1] ?? 0),
});

async function flingReplies(kind: string) {
  const info = await pairedWithLargeHost();
  const id = info.threads[`rich-${kind}`]!;
  const from = phone.lines.length;
  phone.open(threadLink(info, id));
  await onScreen(`thread_rows thread=${id} .*status=Current`, from);
  await sleep(700);
  const frames = await traced(`fling-${kind}`, 11, () =>
    framesWhile(async (read) => {
      for (let index = 0; index < 12; index++) {
        fling(index < 8 ? "older" : "newer");
        await sleep(300);
        read();
      }
    }),
  );
  keep({ case: `fling_${kind}`, rep: 1, ok: frames.frames > 0, ...frames, ...warmth() });
}

async function flingWhileStreaming() {
  const info = await pairedWithLargeHost();
  const id = info.threads.opened!;
  const from = phone.lines.length;
  phone.open(threadLink(info, id));
  await onScreen(`thread_rows thread=${id} .*status=Current`, from);
  const frames = await traced("fling-streaming", 24, () =>
    framesWhile(async (read) => {
      await control("/stream?bytes=16000&ms=25&chunk=24");
      for (let index = 0; index < 22; index++) {
        fling(index % 2 === 0 ? "older" : "newer");
        await sleep(400);
        read();
      }
    }),
  );
  await control(`/settled?id=${id}`);
  await sleep(1_500);
  const end = threadTimeToCurrent(
    threadFrames(phone.lines.slice(from), id),
    0,
    [],
    (await threadNow(id)).messages,
  );
  keep({ case: "fling_streaming", rep: 1, ...end, ...frames, ...warmth() });
}

async function openAndBack() {
  const info = await pairedWithLargeHost();
  const id = await agentThreadOpen(info);
  phone.back();
  await sleep(1_500);
  const newest = await control<{ threads: ReadonlyArray<{ id: string; title: string }> }>(
    "/threads",
    "GET",
  );
  const place = await placeOf(newest.threads.find((thread) => thread.id === id)!.title);
  const opens = rehearsal ? 6 : 20;
  const first: number[] = [];
  await traced("open-and-back", Math.ceil(opens * 1.5) + 2, async () => {
    for (let index = 0; index < opens; index++) {
      const from = phone.lines.length;
      phone.shell(`input tap ${place.x} ${place.y}`);
      const touch = await phone.waitFor(mark(`touch_down thread=${id}`), from, 3_000);
      const frame = await phone.waitFor(mark(`thread_drawn thread=${id}`), from, 3_000);
      if (touch && frame) first.push((frame.atUs - touch.atUs) / 1000);
      await sleep(350);
      phone.back();
      await sleep(550);
    }
  });
  const sorted = first.sort((left, right) => left - right);
  keep({
    case: "open_and_back",
    rep: 1,
    ok: sorted.length === opens,
    ...(sorted.length === opens ? {} : { reason: `${opens - sorted.length} taps opened nothing` }),
    medianMs: sorted[Math.floor(sorted.length / 2)] ?? null,
    p90Ms: sorted[Math.floor(sorted.length * 0.9)] ?? null,
    worstMs: sorted.at(-1) ?? null,
  });
}

async function typing() {
  const info = await pairedWithLargeHost();
  await agentThreadOpen(info);
  const { width, height } = phone.size();
  const field = phone.find("Message") ?? { x: Math.round(width / 2), y: Math.round(height * 0.93) };
  phone.shell(`input tap ${field.x} ${field.y}`);
  await sleep(1_000);
  const chunk = "the%sagent%sreads%sthe%smodule%sand%swrites%sa%ssummary%s".repeat(12);
  for (let index = 0; index < (rehearsal ? 3 : 18); index++) phone.shell(`input text '${chunk}'`);
  const frames = await traced("typing", 14, () =>
    framesWhile(async (read) => {
      for (let index = 0; index < 5; index++) {
        phone.shell("for key in t h e s e; do input text $key; done");
        read();
        phone.back();
        await sleep(400);
        phone.shell(`input tap ${field.x} ${field.y}`);
        await sleep(500);
        read();
      }
    }),
  );
  keep({ case: "typing_long_draft", rep: 1, ok: frames.frames > 0, ...frames });
  phone.shell(`pm clear ${app.pkg}`);
  paired = false;
}

/** His own install, as he has been using it: only how the system compiled it and how fast it starts. */
async function asInstalled() {
  if (!phone.shell(`pm path ${app.pkg}`))
    return keep({ case: "as_installed", rep: 1, ok: true, note: "the app was not on the phone" });
  phone.findComponent();
  const version = /versionName=(\S+)/.exec(phone.shell(`dumpsys package ${app.pkg}`))?.[1];
  const compiled = compiledAs();
  const starts: number[] = [];
  for (let index = 0; index < 5; index++) {
    phone.stop();
    await sleep(1_200);
    starts.push(totalTime(phone.launch()));
    await sleep(800);
  }
  phone.stop();
  keep({ case: "as_installed", rep: 1, ok: true, version, compiled, startsMs: starts });
}

async function coldStarts(compiled: boolean) {
  install(compiled);
  await pairedWithLargeHost();
  const status = compiledAs();
  const systemMs: number[] = [];
  const firstListMs: number[] = [];
  const run = async () => {
    for (let index = 0; index < (rehearsal ? 3 : 6); index++) {
      phone.stop();
      await sleep(1_000);
      const from = phone.lines.length;
      systemMs.push(totalTime(phone.launch()));
      const start = await phone.waitFor(startedPattern, from, 3_000);
      const list = await phone.waitFor(mark("list_drawn .*rows=[1-9]"), from, 5_000);
      if (start && list) firstListMs.push(Math.round((list.atUs - start.atUs) / 1000));
    }
  };
  if (compiled) await traced("cold-start", rehearsal ? 9 : 16, run);
  else await run();
  const name = compiled ? "cold_start_compiled" : "cold_start_not_compiled";
  keep({
    case: name,
    rep: 1,
    ok: firstListMs.length === systemMs.length,
    ...(firstListMs.length === systemMs.length ? {} : { reason: "a start never drew the list" }),
    compiled: status,
    systemMs,
    firstListMs,
  });
}

/** The cases of the last phone run, by the same script and the same recordings. */
async function comparable() {
  const dir = NodePath.join(out, "comparable/round-1/native");
  await host?.stop();
  NodeFS.rmSync(dir, { recursive: true, force: true });
  NodeFS.mkdirSync(dir, { recursive: true });
  const ports = ["--port", String(PORT), "--control-port", String(CONTROL_PORT)];
  const server = NodeChildProcess.spawn(
    "node",
    [NodePath.join(HERE, "env.ts"), "--base-dir", smallDir, ...ports],
    { stdio: ["ignore", NodeFS.openSync(NodePath.join(dir, "env.log"), "a"), "ignore"] },
  );
  try {
    const deadline = Date.now() + 120_000;
    while (!(await control("/info", "GET").catch(() => null))) {
      if (server.exitCode !== null || Date.now() > deadline) throw new Error("no small host");
      await sleep(500);
    }
    const bench = NodeChildProcess.spawn(
      "node",
      [
        NodePath.join(HERE, "bench.ts"),
        "--app",
        "native",
        "--label",
        "native",
        "--round",
        "1",
        "--out",
        dir,
        "--serial",
        serial,
        "--apk",
        apk,
        "--server-port",
        String(PORT),
        "--control-port",
        String(CONTROL_PORT),
        "--only",
        rehearsal ? "cold,fling" : "cold,live,cached,killed,fling,stream",
        "--cold-reps",
        rehearsal ? "2" : "10",
        "--open-reps",
        "3",
        ...(scrcpyServer ? ["--recorder", "scrcpy", "--scrcpy-server", scrcpyServer] : []),
      ],
      { stdio: ["ignore", NodeFS.openSync(NodePath.join(dir, "bench.out"), "a"), "inherit"] },
    );
    const limit = setTimeout(() => bench.kill("SIGTERM"), COMPARABLE_LIMIT_MS);
    await new Promise<void>((resolve) => bench.once("exit", () => resolve()));
    clearTimeout(limit);
    paired = false;
    if (!phone.connected()) throw new CableGone("during the comparable cases");
    const problem = NodePath.join(dir, "error.txt");
    if (bench.exitCode !== 0 && !NodeFS.existsSync(problem))
      NodeFS.writeFileSync(problem, "the comparison did not finish; see bench.out");
    const ok = !NodeFS.existsSync(problem);
    keep({
      case: "comparable",
      rep: 1,
      ok,
      ...(ok ? {} : { reason: NodeFS.readFileSync(problem, "utf8").split("\n")[0]! }),
    });
  } finally {
    await control("/quit").catch(() => server.kill("SIGTERM"));
    NodeFS.rmSync(NodePath.join(dir, "video"), { recursive: true, force: true });
    await phone.attach([PORT, SLOW_PORT]);
    phone.findComponent();
  }
}

async function oneSlowHost(rep: number) {
  await pairedWithLargeHost();
  if (rep === 1) await pair("slow");
  await control("/network?host=slow&rtt=1500&handshakes=2");
  await returnToThread("return_with_a_slow_host", rep, { seconds: 15, events: 52 });
  await control("/network?host=slow&rtt=0");
}

const wait = (seconds: number) => (rehearsal ? Math.min(seconds, 14) : seconds);

type Case = readonly [name: string, reps: number, run: (rep: number) => Promise<unknown>];
const CASES: ReadonlyArray<Case> = [
  ["as_installed", 1, asInstalled],
  ["cold_start_not_compiled", 1, () => coldStarts(false)],
  ["cold_start_compiled", 1, () => coldStarts(true)],
  ["tap_changed_thread", rehearsal ? 2 : 6, openChanged],
  ["host_event_to_screen", 1, hostToPhone],
  ["open_and_back", 1, openAndBack],
  ["return_5s", 3, (rep) => returnToThread("return_5s", rep, { seconds: 5, events: 8 })],
  [
    "return_5s_dead_socket",
    2,
    (rep) =>
      returnToThread("return_5s_dead_socket", rep, {
        seconds: 5,
        events: 8,
        before: () => control("/network?silence=1"),
      }),
  ],
  ["return_15s", 3, (rep) => returnToThread("return_15s", rep, { seconds: 15, events: 14 })],
  [
    "return_1min",
    2,
    (rep) => returnToThread("return_1min", rep, { seconds: wait(60), events: 52 }),
  ],
  [
    "return_15s_5min_of_work",
    2,
    (rep) => returnToThread("return_15s_5min_of_work", rep, { seconds: 15, events: 169 }),
  ],
  [
    "return_15s_1h_of_work",
    2,
    (rep) =>
      returnToThread("return_15s_1h_of_work", rep, { seconds: 15, events: 634, threads: 10 }),
  ],
  ["return_to_list_10_changed", 2, returnToList],
  ["host_restarted", 2, hostRestart],
  ["network_changed", 2, networkChanged],
  ["cold_after_a_day_list", 2, afterADay],
  ["return_with_a_slow_host", 2, oneSlowHost],
  ...Object.keys(RICH_REPLIES).map(
    (kind) => [`fling_${kind}`, 1, () => flingReplies(kind)] as const,
  ),
  ["fling_streaming", 1, flingWhileStreaming],
  ["typing_long_draft", 1, typing],
  ["comparable", 1, comparable],
  [
    "return_5min",
    1,
    (rep) => returnToThread("return_5min", rep, { seconds: wait(300), events: 169 }),
  ],
];

async function cableBack() {
  log("the cable is out; the phone puts its own settings back, and this waits for it");
  const deadline = Date.now() + CABLE_PATIENCE_MS;
  while (!phone.connected()) {
    if (Date.now() > deadline) throw new Error("the phone never came back");
    await sleep(1_000);
  }
  await sleep(2_000);
  await phone.attach([PORT, SLOW_PORT]);
  log("the phone is back; going on");
}

async function attempt(name: string, rep: number, run: (rep: number) => Promise<unknown>) {
  for (let tries = 1; ; tries++) {
    try {
      return await run(rep);
    } catch (error) {
      if (error instanceof CableGone || !phone.connected()) {
        await cableBack();
        if (tries < 4) continue;
      }
      paired = false;
      return keep({
        case: name,
        rep,
        ok: false,
        reason: error instanceof Error ? error.message : String(error),
      });
    }
  }
}

async function finish() {
  await host?.stop().catch(() => {});
  if (!phone.connected()) return log("the phone is gone; its own watchdog restores its settings");
  const wrong = await phone.detach().then(() => phone.restoreSettings());
  log(
    wrong.length ? `SETTINGS NOT RESTORED: ${wrong.join("; ")}` : "phone settings are as they were",
  );
}

async function main() {
  if (!phone.connected()) throw new Error(`no device ${serial}`);
  await phone.attach([PORT, SLOW_PORT]);
  while (phone.locked()) {
    log("the phone is locked; unlock it and leave it unlocked");
    await sleep(3_000);
  }
  NodeFS.writeFileSync(
    NodePath.join(out, "device.json"),
    JSON.stringify(
      {
        model: phone.shell("getprop ro.product.model"),
        android: phone.shell("getprop ro.build.version.release"),
        apk: NodePath.basename(apk),
        startedAt: new Date(started).toISOString(),
        clock: phone.clock,
        rehearsal,
      },
      null,
      2,
    ),
  );
  log(`clock known to ${(phone.clock.errorUs / 1000).toFixed(2)} ms`);
  if (phone.shell(`pm path ${app.pkg}`)) phone.findComponent();
  for (const [name, reps, run] of CASES) {
    if (only.length && !only.some((wanted) => name.startsWith(wanted))) continue;
    for (let rep = 1; rep <= reps; rep++) {
      if (done(name, rep)) continue;
      if (Date.now() - started > stopAfterMs)
        return log(`out of time before ${name} #${rep}; the same command goes on from here`);
      await attempt(name, rep, run);
    }
  }
  if (userApk) {
    phone.adb(["uninstall", app.pkg]);
    phone.adb(["install", "-r", NodePath.resolve(userApk)], 300_000);
    phone.shell(`cmd package compile -m speed-profile -f ${app.pkg}`, 300_000);
    log(`installed ${NodePath.basename(userApk)} for him to pair and use`);
  }
}

let stopping = false;
for (const signal of ["SIGINT", "SIGTERM", "SIGHUP"] as const)
  process.on(signal, () => {
    if (stopping) return;
    stopping = true;
    void finish().finally(() => process.exit(130));
  });

main()
  .catch((error) => {
    log(`STOPPED: ${error instanceof Error ? error.stack : String(error)}`);
    process.exitCode = 1;
  })
  .finally(() => finish())
  .finally(() => process.exit());
