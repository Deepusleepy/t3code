#!/usr/bin/env node
// oxlint-disable effecttsgo/node-builtin-import, effecttsgo/global-timers, effecttsgo/global-date, effecttsgo/global-console, effecttsgo/global-fetch, effecttsgo/extends-native-error -- host-side benchmark driver: adb, server subprocesses and files, no Effect runtime.
/**
 * Unattended cases on a phone someone uses, against the large invented host. It acts on one app,
 * only while that app is in front; anything else ends the run and puts the phone back. Every case is
 * written down as it ends, and the same command goes on where a run stopped. Usage: README.md.
 */
import * as NodeChildProcess from "node:child_process";
import * as NodeCrypto from "node:crypto";
import * as NodeFS from "node:fs";
import * as NodePath from "node:path";

import { buildDexMetadataForApk } from "./apk-profile.ts";
import { perfApp } from "./apps.ts";
import {
  listTimeToCurrent,
  markName,
  skippedFrames,
  threadFrames,
  threadTimeToCurrent,
  type TimeToCurrent,
} from "./current.ts";
import { arg } from "./env.ts";
import { RICH_REPLIES } from "./fixtures.ts";
import { frameSummary, parseFramestats, parseGfxinfo, type FrameRow } from "./frames.ts";
import type { HostMessage } from "./large-host.ts";
import { CableGone, NotInFront, Phone } from "./phone.ts";

const HERE = import.meta.dirname;
const out = NodePath.resolve(arg("out"));
const apk = NodePath.resolve(arg("apk"));
const userApk = NodePath.resolve(arg("user-apk"));
const largeDir = NodePath.resolve(arg("large-dir"));
const rehearsal = process.argv.includes("--rehearsal");
const only = arg("only", "").split(",").filter(Boolean);
const PORT = Number(arg("port", "47731"));
const CONTROL_PORT = PORT + 1;
const SLOW_PORT = PORT + 2;
const PORTS = [PORT, SLOW_PORT];
const CABLE_PATIENCE_MS = (rehearsal ? 3 : 15) * 60_000;
const CLOCK_MAY_MOVE_MS = 5;
const stopAfterMs = Number(arg("stop-after", "40")) * 60_000;

const run = NodeCrypto.randomBytes(4).toString("hex");
const started = Date.now();
NodeFS.mkdirSync(out, { recursive: true });
const log = (text: string) => {
  const line = `[${((Date.now() - started) / 60_000).toFixed(1)} min] ${text}`;
  console.log(line);
  NodeFS.appendFileSync(NodePath.join(out, "run.log"), `${line}\n`);
};

class Stopped extends Error {}
const stop = new AbortController();
for (const signal of ["SIGINT", "SIGTERM", "SIGHUP"] as const)
  process.on(signal, () => stop.abort(new Stopped(`stopped by ${signal}`)));

const app = perfApp("native");
const phone = new Phone({
  serial: arg("serial"),
  pkg: app.pkg,
  out,
  run,
  say: log,
  stop: stop.signal,
});
const sleep = (ms: number) => phone.sleep(ms);

interface Outcome {
  readonly ok: boolean;
  readonly reason?: string;
  readonly [key: string]: unknown;
}
interface Result extends Outcome {
  readonly case: string;
  readonly rep: number;
}
const RESULTS = NodePath.join(out, "cases.jsonl");
const results: Result[] = NodeFS.existsSync(RESULTS)
  ? NodeFS.readFileSync(RESULTS, "utf8")
      .split("\n")
      .filter(Boolean)
      .map((line) => JSON.parse(line) as Result)
  : [];
const isDone = (name: string, rep: number) =>
  results.some((result) => result.case === name && result.rep === rep);
const keep = (result: Result) => {
  results.push(result);
  NodeFS.appendFileSync(RESULTS, `${JSON.stringify(result)}\n`);
  const { case: name, rep, ok, reason, ...rest } = result;
  log(`${name} #${rep} ${ok ? "ok" : `FAILED: ${reason}`} ${JSON.stringify(rest).slice(0, 240)}`);
};

async function control<T>(path: string, method = "POST", limitMs = 180_000): Promise<T> {
  const response = await fetch(`http://127.0.0.1:${CONTROL_PORT}${path}`, {
    method,
    signal: AbortSignal.any([stop.signal, AbortSignal.timeout(limitMs)]),
  });
  if (!response.ok) throw new Error(`${path}: ${await response.text()}`);
  return (await response.json()) as T;
}

interface HostInfo {
  readonly run: string;
  readonly threads: Record<string, string>;
  readonly main: { readonly environmentId: string };
}
interface Work {
  readonly events: number;
  readonly threads: number;
  readonly changed: ReadonlyArray<string>;
  readonly renamed: { readonly id: string; readonly title: string };
}

const messagesOf = async (id: string) =>
  (
    await control<{ messages: ReadonlyArray<HostMessage> }>(
      `/thread?id=${encodeURIComponent(id)}`,
      "GET",
    )
  ).messages;
const titles = async () => {
  const { threads } = await control<{ threads: Array<{ id: string; title: string }> }>(
    "/threads",
    "GET",
  );
  return new Map(threads.map((thread) => [thread.id, thread.title]));
};

/** The invented host: its process, group and throwaway copies belong to this run from the first line. */
let server: NodeChildProcess.ChildProcess | null = null;
let info: HostInfo | null = null;
async function largeHost(): Promise<HostInfo> {
  if (info) return info;
  const child = NodeChildProcess.spawn(
    "node",
    [NodePath.join(HERE, "large-host.ts"), "run", "--run", run, "--base-dir", largeDir].concat([
      "--port",
      String(PORT),
      "--slow-port",
      String(SLOW_PORT),
      "--control-port",
      String(CONTROL_PORT),
    ]),
    {
      detached: true,
      stdio: ["pipe", NodeFS.openSync(NodePath.join(out, "host.log"), "a"), "inherit"],
    },
  );
  server = child;
  const deadline = Date.now() + 120_000;
  while (Date.now() < deadline && child.exitCode === null) {
    const answer = await control<HostInfo>("/info", "GET", 5_000).catch(() => null);
    if (answer && answer.run !== run)
      throw new Error(`port ${CONTROL_PORT} belongs to another run; it was left alone`);
    if (answer) return (info = answer);
    await sleep(500);
  }
  throw new Error(`the invented host did not start; see ${out}/host.log`);
}

/** The host quits when its input closes; its whole group is ended if it does not within the limit. */
async function closeHost() {
  const child = server;
  if (!child) return;
  if (child.exitCode === null && child.signalCode === null) {
    const exited = new Promise<void>((resolve) => child.once("exit", () => resolve()));
    child.stdin!.end();
    const limit = setTimeout(() => process.kill(-child.pid!, "SIGKILL"), 30_000);
    await exited;
    clearTimeout(limit);
  }
  for (const copy of [largeDir, `${largeDir}-slow`])
    NodeFS.rmSync(copy, { recursive: true, force: true });
}

const mark = (name: string) => new RegExp(`T3Perf\\s*: ${name}`);

async function marked(name: string, from: number, limitMs = 20_000) {
  const line = await phone.waitFor(mark(name), from, limitMs);
  if (!line) throw new Error(`the app never logged ${name}`);
  return line;
}

async function pair(which: "main" | "slow") {
  const from = phone.lines.length;
  const { url } = await control<{ url: string }>(`/pairing?host=${which}`);
  await phone.open(app.pairLink(url));
  await marked("socket_open", from, 30_000);
  await marked("list_rows .*threads=\\w", from, 60_000);
  await sleep(2_000);
}

let paired = false;
let slowPaired = false;
async function pairedWithLargeHost(): Promise<HostInfo> {
  const host = await largeHost();
  if (!paired) {
    if (!(await isOn(apk))) await installMeasured(true);
    await phone.shell(`pm clear ${app.pkg}`);
    await phone.shell(`pm grant ${app.pkg} android.permission.POST_NOTIFICATIONS`);
    slowPaired = false;
    await pair("main");
    paired = true;
  }
  return host;
}

const digestOf = (file: string) =>
  NodeCrypto.createHash("md5").update(NodeFS.readFileSync(file)).digest("hex");

const installedPath = async () =>
  (await phone.shell(`pm path ${app.pkg}`)).split("\n")[0]!.replace("package:", "");

async function isOn(file: string) {
  const path = await installedPath();
  return path !== "" && (await phone.shell(`md5sum '${path}'`)).startsWith(digestOf(file));
}

/** What the phone says about how the app is compiled. */
const compiledAs = async () =>
  /\[status=([^\]]+)\]/.exec(
    await phone.shell(`dumpsys package dexopt | grep -A6 '\\[${app.pkg}\\]'`),
  )?.[1] ?? "unknown";

const INSTALL_LIMIT_MS = 180_000;
const REPLACED = NodePath.join(out, "his-build-was-replaced");

/** Replaces the app and wipes its data. Some systems refuse the profile file; the app's own receiver then installs the one inside the APK. */
async function install(file: string, compile: boolean) {
  const installer = /installerPackageName=(\S+)/.exec(
    await phone.shell(`dumpsys package ${app.pkg} | grep -m1 installerPackageName`),
  )?.[1];
  if (installer && !["null", "com.android.shell"].includes(installer))
    throw new Error(`${app.pkg} was installed by ${installer}; not replacing it`);
  paired = false;
  const profile = compile ? buildDexMetadataForApk(file, NodePath.join(out, "dm")) : null;
  const put = (files: ReadonlyArray<string>) =>
    phone.adb(
      [files.length > 1 ? "install-multiple" : "install", "-r", "-g", ...files],
      INSTALL_LIMIT_MS,
    );
  const refused = (error: unknown) => {
    if (error instanceof CableGone) throw error;
    return false;
  };
  const withProfile = profile ? await put([file, profile]).then(() => true, refused) : false;
  if (!withProfile) await put([file]);
  NodeFS.writeFileSync(REPLACED, "");
  await phone.shell(`pm clear ${app.pkg}`);
  if (profile && !withProfile)
    await phone.shell(
      `am broadcast --include-stopped-packages -a androidx.profileinstaller.action.INSTALL_PROFILE ${app.pkg}/androidx.profileinstaller.ProfileInstallReceiver`,
    );
  if (!compile) await phone.shell(`pm art clear-app-profiles ${app.pkg}`);
  await phone.shell(
    `cmd package compile -m ${compile ? "speed-profile" : "verify"} -f ${app.pkg}`,
    INSTALL_LIMIT_MS,
  );
  await phone.findComponent();
}

async function installMeasured(compile: boolean) {
  await install(apk, compile);
  await phone.followLog();
}

const threadLink = (host: HostInfo, id: string) => app.threadLink(host.main.environmentId, id);

/** Looks until [judge] has a time or the limit passes, then once more when all is quiet. */
async function settledJudgement(judge: () => TimeToCurrent, quietMs: number) {
  const deadline = Date.now() + 25_000;
  while (judge().currentMs === null && Date.now() < deadline) {
    phone.mustHaveLog();
    await sleep(50);
  }
  await sleep(quietMs);
  await phone.mustBeInFront();
  return judge();
}

async function untilCurrent(
  threadId: string,
  begin: number,
  run: { startUs: number; visibleUs?: number; atStart: ReadonlyArray<HostMessage> },
) {
  const judge = (atEnd: ReadonlyArray<HostMessage>) =>
    threadTimeToCurrent(phone.lines.slice(begin), threadId, {
      ...run,
      endUs: phone.timeOf(Date.now()),
      atEnd,
    });
  await settledJudgement(() => judge(run.atStart), 1_500);
  await control(`/settled?id=${encodeURIComponent(threadId)}`);
  return judge(await messagesOf(threadId));
}

async function untilListed(begin: number, startUs: number, work: Work) {
  const truth = { ...work, titles: await titles() };
  const time = await settledJudgement(
    () => listTimeToCurrent(phone.lines.slice(begin), startUs, truth),
    1_500,
  );
  return { ...time, renamed: work.renamed.title };
}

/** The first time each step on the wire was logged after the start. */
const wireSince = (begin: number, startUs: number) => {
  const after = phone.lines.slice(begin).filter((line) => line.atUs >= startUs);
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

/** Opens the thread the agent works in and waits until it is right, so that a case starts from a known screen. */
async function agentThreadOpen(host: HostInfo) {
  await phone.forceStop();
  const begin = phone.lines.length;
  const id = host.threads.agent!;
  const atStart = await messagesOf(id);
  const { startUs } = await phone.open(threadLink(host, id));
  const time = await untilCurrent(id, begin, { startUs, atStart });
  if (!time.ok) throw new Error(`the chat was not right before the case began: ${time.reason}`);
  return id;
}

async function away(seconds: number, meanwhile: () => Promise<Work>) {
  const left = phone.lines.length;
  await phone.home();
  const hidden = await marked("app_hidden", left, 5_000);
  const work = await meanwhile();
  await sleep(Math.max(0, seconds * 1000 - (phone.timeOf(Date.now()) - hidden.atUs) / 1000));
  return { work, hiddenUs: hidden.atUs };
}

async function backInFront() {
  const from = phone.lines.length;
  const { startUs } = await phone.launch();
  const front = await marked("app_front", from, 10_000);
  return { startUs, visibleUs: front.atUs, from };
}

interface Away {
  readonly seconds: number;
  readonly events: number;
  readonly threads?: number;
  readonly before?: () => Promise<unknown>;
}

async function returnToThread(options: Away): Promise<Outcome> {
  const host = await pairedWithLargeHost();
  const begin = phone.lines.length;
  const id = await agentThreadOpen(host);
  await options.before?.();
  const gone = await away(options.seconds, () =>
    control<Work>(`/work?events=${options.events}&threads=${options.threads ?? 1}`),
  );
  const atStart = await messagesOf(id);
  const back = await backInFront();
  const time = await untilCurrent(id, begin, { ...back, atStart });
  return {
    ...time,
    events: gone.work.events,
    awaySeconds: Math.round((back.startUs - gone.hiddenUs) / 1e5) / 10,
    socketClosedWhileAway: phone.lines
      .slice(begin, back.from)
      .some((line) => line.atUs > gone.hiddenUs && mark("socket_closed").test(line.text)),
    ...wireSince(back.from, back.startUs),
  };
}

async function returnToList(): Promise<Outcome> {
  const host = await pairedWithLargeHost();
  await agentThreadOpen(host);
  await phone.back();
  await sleep(1_000);
  const begin = phone.lines.length;
  const gone = await away(15, () => control<Work>("/work?events=634&threads=10"));
  const back = await backInFront();
  const time = await untilListed(begin, back.startUs, gone.work);
  return {
    ...time,
    events: gone.work.events,
    awaySeconds: Math.round((back.startUs - gone.hiddenUs) / 1e5) / 10,
  };
}

/** Work for the agent and then for seven others, so that its row is in the lower half of the list. */
const workBelowOthers = () => control<Work>("/work?events=172&threads=8");

async function tapChanged(): Promise<Outcome> {
  const host = await pairedWithLargeHost();
  const id = host.threads.agent!;
  await phone.forceStop();
  let begin = phone.lines.length;
  const { startUs } = await phone.launch();
  await marked("list_rows .*threads=\\w", begin);
  const work = await workBelowOthers();
  const listed = await untilListed(begin, startUs, work);
  if (!listed.ok) throw new Error(`the list was not right before the tap: ${listed.reason}`);
  const atStart = await messagesOf(id);
  begin = phone.lines.length;
  await phone.tapOn((await titles()).get(id)!);
  const touch = await marked(`touch_down thread=${id}`, begin, 5_000);
  const time = await untilCurrent(id, begin, { startUs: touch.atUs, atStart });
  const first = threadFrames(phone.lines.slice(begin), id)[0];
  return {
    ...time,
    events: work.events,
    firstModelMs: first ? Math.round((first.atUs - touch.atUs) / 100) / 10 : null,
    ...wireSince(begin, touch.atUs),
  };
}

async function openAndBack(): Promise<Outcome> {
  const host = await pairedWithLargeHost();
  const id = await agentThreadOpen(host);
  const title = (await titles()).get(id)!;
  await phone.back();
  await sleep(1_000);
  const before = phone.lines.length;
  const startUs = phone.timeOf(Date.now());
  const listed = await untilListed(before, startUs, await workBelowOthers());
  if (!listed.ok) throw new Error(`the list was not right before the taps: ${listed.reason}`);
  const opens = rehearsal ? 5 : 12;
  const firstMs: number[] = [];
  const begin = phone.lines.length;
  for (let index = 0; index < opens; index++) {
    await sleep(600);
    const from = phone.lines.length;
    await phone.tapOn(title);
    const touch = await marked(`touch_down thread=${id}`, from, 3_000);
    const frame = await marked(`thread_drawn .*thread=${id}`, from, 3_000);
    firstMs.push(Math.round((frame.atUs - touch.atUs) / 100) / 10);
    await sleep(350);
    await phone.back();
  }
  return { ok: true, firstMs, skippedFrames: skippedFrames(phone.lines.slice(begin)) };
}

async function hostRestarted(): Promise<Outcome> {
  const host = await pairedWithLargeHost();
  const begin = phone.lines.length;
  const id = await agentThreadOpen(host);
  const down = phone.lines.length;
  const work = await control<Work & { backAtMs: number }>("/restart?down=8000&events=20");
  const atStart = await messagesOf(id);
  const startUs = phone.timeOf(work.backAtMs);
  const time = await untilCurrent(id, begin, { startUs, atStart });
  const lost = phone.lines.slice(down).some((line) => mark("socket_closed").test(line.text));
  return {
    ...time,
    ...(lost ? {} : { ok: false, reason: "the app never lost its connection" }),
    events: work.events,
    ...wireSince(down, startUs),
  };
}

/** The connection dies and work is waiting before the network goes, so what is timed is the network coming back. */
async function networkChanged(): Promise<Outcome> {
  const host = await pairedWithLargeHost();
  const begin = phone.lines.length;
  const id = await agentThreadOpen(host);
  await control("/network?silence=1");
  const work = await control<Work>("/work?events=52");
  const atStart = await messagesOf(id);
  const from = phone.lines.length;
  try {
    await phone.change("wifi", "0");
    const gone = await marked("network_(lost|back via=mobile)", from, 15_000);
    const at = phone.lines.indexOf(gone);
    if (!(await phone.waitFor(mark("network_back"), at, 4_000))) await phone.putBack("wifi");
    const back = await marked("network_back", at, 30_000);
    const time = await untilCurrent(id, begin, { startUs: back.atUs, atStart });
    return {
      ...time,
      events: work.events,
      withoutNetworkMs: back === gone ? null : Math.round((back.atUs - gone.atUs) / 1000),
      via: /via=(\w+)/.exec(back.text)![1],
      ...wireSince(from, back.atUs),
    };
  } finally {
    await phone.putBack("wifi");
  }
}

/** Each step of a working agent is a message the host stored at a known time. */
async function hostToModel(): Promise<Outcome> {
  const host = await pairedWithLargeHost();
  const id = await agentThreadOpen(host);
  const begin = phone.lines.length;
  const steps = rehearsal ? 12 : 40;
  const { sequence } = await control<{ sequence: number }>(`/agent?steps=${steps}&gap=350`);
  await sleep(steps * 370 + 500);
  await control(`/settled?id=${id}`);
  await sleep(1_500);
  await phone.mustBeInFront();
  const events = await control<ReadonlyArray<{ at: string; id: string; digest: string }>>(
    `/message-events?id=${id}&after=${sequence}`,
    "GET",
  );
  const lines = phone.lines.slice(begin);
  const frames = threadFrames(lines, id);
  const written = Map.groupBy(events, (event) => event.id);
  const delaysMs: number[] = [];
  for (const [message, versions] of written) {
    const digests = new Set(versions.map((version) => version.digest));
    const storedUs = phone.timeOf(Date.parse(versions[0]!.at));
    const frame = frames.find(
      ({ atUs, shown }) =>
        atUs >= storedUs &&
        shown.some((each) => each.id === markName(message) && digests.has(each.digest)),
    );
    if (frame) delaysMs.push((frame.atUs - storedUs) / 1000);
  }
  const atEnd = await messagesOf(id);
  const end = threadTimeToCurrent(lines, id, { startUs: 0, endUs: 0, atStart: atEnd, atEnd });
  const enough = delaysMs.length >= written.size / 2;
  return {
    ok: end.ok && enough,
    ...(end.ok ? {} : { reason: end.reason! }),
    ...(end.ok && !enough
      ? { reason: `only ${delaysMs.length} of ${written.size} messages were ever drawn` }
      : {}),
    messages: written.size,
    delaysMs: delaysMs.map((delay) => Math.round(delay * 10) / 10),
    clockErrorMs: phone.clock.errorUs / 1000,
    skippedFrames: end.skippedFrames,
  };
}

const listArea = async () => {
  const [largest] = (await phone.nodes())
    .filter((node) => node.scrolls)
    .map(({ box }) => box)
    .sort((one, other) => other.bottom - other.top - (one.bottom - one.top));
  if (!largest) throw new Error("nothing on the screen scrolls");
  return largest;
};
const textOnScreen = async () =>
  (await phone.nodes()).map((node) => `${node.text}@${node.box.top}`).join("|");

async function flings(id: string, whileMoving: () => Promise<unknown>, count: number) {
  const host = await pairedWithLargeHost();
  const begin = phone.lines.length;
  const atStart = await messagesOf(id);
  const { startUs } = await phone.open(threadLink(host, id));
  const opened = await untilCurrent(id, begin, { startUs, atStart });
  if (!opened.ok) throw new Error(`the chat was not right before the flings: ${opened.reason}`);
  const area = await listArea();
  const older = () => phone.swipe(area, 0.3, 0.8);
  const newer = () => phone.swipe(area, 0.8, 0.3);
  const still = await textOnScreen();
  await older();
  await sleep(1_000);
  if ((await textOnScreen()) === still) throw new Error("the chat did not move under a fling");
  const rows = new Map<number, FrameRow>();
  const read = async () =>
    parseFramestats(await phone.shell(`dumpsys gfxinfo ${app.pkg} framestats`), rows);
  await phone.shell(`dumpsys gfxinfo ${app.pkg} reset`);
  await whileMoving();
  for (let index = 0; index < count; index++) {
    await (index % 3 === 2 ? newer() : older());
    await sleep(300);
    await read();
  }
  await sleep(700);
  await read();
  await phone.mustBeInFront();
  const system = parseGfxinfo(await phone.shell(`dumpsys gfxinfo ${app.pkg}`));
  const memory = await phone.shell(`dumpsys meminfo ${app.pkg}`);
  const battery = await phone.shell("dumpsys battery");
  return {
    ok: rows.size >= count * 5,
    ...(rows.size >= count * 5 ? {} : { reason: `only ${rows.size} frames were drawn` }),
    ...frameSummary([...rows.values()]),
    systemFrames: system.totalFrames,
    deadlineMissed: system.deadlineMissed,
    memoryMb: Math.round(Number(/TOTAL PSS:\s+(\d+)/.exec(memory)?.[1] ?? Number.NaN) / 1024),
    batteryC: Number(/temperature: (\d+)/.exec(battery)?.[1] ?? Number.NaN) / 10,
  };
}

const flingReply = async (kind: string): Promise<Outcome> => {
  const host = await pairedWithLargeHost();
  return flings(host.threads[`rich-${kind}`]!, async () => {}, 12);
};

async function flingWhileStreaming(): Promise<Outcome> {
  const host = await pairedWithLargeHost();
  const id = host.threads.opened!;
  const begin = phone.lines.length;
  const frames = await flings(
    id,
    () => control("/stream?bytes=16000&ms=25&chunk=24"),
    rehearsal ? 12 : 22,
  );
  await control(`/settled?id=${id}`);
  await sleep(2_000);
  const atEnd = await messagesOf(id);
  const end = threadTimeToCurrent(phone.lines.slice(begin), id, {
    startUs: 0,
    endUs: 0,
    atStart: atEnd,
    atEnd,
  });
  return end.ok ? frames : { ...frames, ok: false, reason: end.reason! };
}

const allTimed = (times: ReadonlyArray<number>) =>
  times.every(Number.isFinite)
    ? { ok: true }
    : { ok: false, reason: "the phone gave no time for one of the starts" };

/** The install someone has been using: only how the system compiled it and how fast it starts. */
async function asInstalled(): Promise<Outcome> {
  if (NodeFS.existsSync(REPLACED))
    return { ok: false, reason: "his build was already replaced, so it cannot be measured" };
  if (!(await installedPath())) return { ok: false, reason: "the app was not on the phone" };
  await phone.findComponent();
  const systemMs: number[] = [];
  for (let index = 0; index < 5; index++) {
    await phone.forceStop();
    await sleep(1_200);
    systemMs.push((await phone.launch()).totalMs);
    await sleep(800);
  }
  await phone.forceStop();
  return { ...allTimed(systemMs), compiled: await compiledAs(), systemMs };
}

async function coldStarts(compile: boolean): Promise<Outcome> {
  await installMeasured(compile);
  const compiled = await compiledAs();
  if (compiled !== (compile ? "speed-profile" : "verify"))
    return { ok: false, reason: `the phone says the app is compiled as ${compiled}`, compiled };
  await pairedWithLargeHost();
  const systemMs: number[] = [];
  const firstListMs: number[] = [];
  for (let index = 0; index < (rehearsal ? 3 : 6); index++) {
    await phone.forceStop();
    await sleep(1_000);
    const from = phone.lines.length;
    const { startUs, totalMs } = await phone.launch();
    const list = await marked("list_drawn .*rows=[1-9]", from, 8_000);
    systemMs.push(totalMs);
    firstListMs.push(Math.round((list.atUs - startUs) / 1000));
    await sleep(500);
  }
  return { ...allTimed(systemMs), compiled, systemMs, firstListMs };
}

async function withASlowHost(): Promise<Outcome> {
  await pairedWithLargeHost();
  if (!slowPaired) {
    await pair("slow");
    slowPaired = true;
  }
  const answered = async () =>
    (await control<{ answered: number }>("/connections?host=slow", "GET")).answered > 0;
  await control("/network?host=slow&rtt=1500&handshakes=2");
  try {
    const untilConnected = async () => {
      const deadline = Date.now() + 30_000;
      while (!(await answered())) {
        if (Date.now() > deadline) throw new Error("the slow host was never connected");
        await sleep(200);
      }
    };
    const time = await returnToThread({ seconds: 15, events: 52, before: untilConnected });
    await untilConnected();
    return time;
  } finally {
    await control("/network?host=slow&rtt=0");
  }
}

interface Case {
  readonly name: string;
  readonly reps: number;
  readonly run: () => Promise<Outcome>;
}
const back = (name: string, options: Away): Case => ({
  name,
  reps: rehearsal ? 1 : 3,
  run: () => returnToThread(options),
});
const once = (name: string, run: () => Promise<Outcome>): Case => ({ name, reps: 1, run });
const thrice = (name: string, run: () => Promise<Outcome>): Case => ({
  name,
  reps: rehearsal ? 1 : 3,
  run,
});
const CASES: ReadonlyArray<Case> = [
  once("as_installed", asInstalled),
  once("cold_start_not_compiled", () => coldStarts(false)),
  once("cold_start_compiled", () => coldStarts(true)),
  { name: "tap_changed_thread", reps: rehearsal ? 2 : 5, run: tapChanged },
  once("host_to_model", hostToModel),
  once("open_and_back", openAndBack),
  back("return_5s", { seconds: 5, events: 8 }),
  back("return_5s_dead_socket", {
    seconds: 5,
    events: 8,
    before: () => control("/network?silence=1"),
  }),
  back("return_15s", { seconds: 15, events: 14 }),
  back("return_15s_5min_of_work", { seconds: 15, events: 169 }),
  back("return_15s_1h_of_work", { seconds: 15, events: 634, threads: 10 }),
  thrice("return_to_list_10_changed", returnToList),
  thrice("host_restarted", hostRestarted),
  thrice("network_changed", networkChanged),
  back("return_1min", { seconds: rehearsal ? 20 : 60, events: 52 }),
  thrice("return_with_a_slow_host", withASlowHost),
  ...Object.keys(RICH_REPLIES).map((kind) => once(`fling_${kind}`, () => flingReply(kind))),
  once("fling_streaming", flingWhileStreaming),
];

async function cableBack() {
  log("the cable is out; waiting for it. The phone puts its own settings back after two minutes");
  const deadline = Date.now() + CABLE_PATIENCE_MS;
  while (!(await phone.connected())) {
    if (Date.now() > deadline) throw new Error("the phone never came back");
    await sleep(1_000);
  }
  await sleep(2_000);
  await phone.attach(PORTS);
  await phone.ready(5 * 60_000);
  log("the phone is back, with its log, ports, settings and clock; the lost case runs again");
}

/** A case lost to the cable runs again; anything else in front ends the run; all else is a failed case. */
async function attempt(each: Case, rep: number) {
  for (let cables = 0; ;) {
    try {
      const outcome = await each.run();
      phone.mustHaveLog();
      const movedMs = await phone.matchClocks();
      return keep({
        case: each.name,
        rep,
        ...outcome,
        ...(movedMs > CLOCK_MAY_MOVE_MS
          ? { ok: false, reason: `the clocks moved ${movedMs.toFixed(1)} ms apart meanwhile` }
          : {}),
      });
    } catch (error) {
      stop.signal.throwIfAborted();
      if (error instanceof NotInFront) throw error;
      paired = false;
      if (error instanceof CableGone || phone.logEnded() || !(await phone.connected())) {
        if (++cables > 3) throw error;
        await cableBack();
        continue;
      }
      if (!(await phone.isFront(true)))
        throw new NotInFront("something else came to the front, so nothing more was touched");
      return keep({
        case: each.name,
        rep,
        ok: false,
        reason: error instanceof Error ? error.message : String(error),
      });
    }
  }
}

async function measure() {
  if (!(await phone.connected())) throw new Error("the phone is not connected");
  NodeFS.writeFileSync(
    NodePath.join(out, "plan.json"),
    JSON.stringify(
      {
        phone: await phone.shell("getprop ro.product.model"),
        android: await phone.shell("getprop ro.build.version.release"),
        apk: NodePath.basename(apk),
        startedAt: new Date(started).toISOString(),
        rehearsal,
        cases: CASES.map(({ name, reps }) => ({ name, reps })),
      },
      null,
      2,
    ),
  );
  await phone.attach(PORTS);
  await phone.ready(10 * 60_000);
  log(`clocks matched to ${(phone.clock.errorUs / 1000).toFixed(2)} ms`);
  if (await isOn(apk)) {
    await phone.findComponent();
    await phone.followLog();
  }
  for (const each of CASES) {
    if (only.length && !only.some((wanted) => each.name.startsWith(wanted))) continue;
    for (let rep = 1; rep <= each.reps; rep++) {
      if (isDone(each.name, rep)) continue;
      if (Date.now() - started > stopAfterMs)
        return log(`out of time before ${each.name} #${rep}; the same command goes on from here`);
      await attempt(each, rep);
    }
  }
}

/** The phone never ends without the app or with the measuring build unless that is said out loud. */
async function normalBuild() {
  await phone.forceStop();
  let refused = "";
  if (!(await installedPath()) || (await isOn(apk)))
    await install(userApk, true).catch((error: unknown) => (refused = String(error)));
  const fix = `Run: adb -s ${phone.serial} install -r ${userApk}`;
  if (!(await installedPath())) throw new Error(`FAST IS NOT ON THE PHONE. ${fix} ${refused}`);
  if (await isOn(apk)) throw new Error(`THE MEASURING BUILD IS STILL ON IT. ${fix} ${refused}`);
  log(
    (await isOn(userApk))
      ? `checked: the normal build is on the phone, compiled as ${await compiledAs()}`
      : "checked: his own build is still on the phone",
  );
}

/** The one way out, whatever ended the run. */
async function putBack() {
  await closeHost().catch((error: unknown) => log(`the host did not close: ${String(error)}`));
  const problems = await phone.release(normalBuild);
  for (const problem of problems) log(`NOT PUT BACK: ${problem}`);
  if (!problems.length) log("the settings, ports and files of the phone are as they were");
}

try {
  await measure();
} catch (error) {
  const cause: unknown = stop.signal.aborted ? stop.signal.reason : error;
  log(`STOPPED: ${cause instanceof Error ? cause.message : String(cause)}`);
  process.exitCode = 1;
}
await putBack();
process.exit();
