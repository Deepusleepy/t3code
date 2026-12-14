#!/usr/bin/env node
// oxlint-disable effecttsgo/node-builtin-import, effecttsgo/global-timers, effecttsgo/global-console, effecttsgo/global-fetch -- host-side capture over adb.
/**
 * UI parity screenshots of one app against env.ts's seeded server: thread list, the short chat
 * (markdown, code block, tool rows), the composer with text, and a reply mid-stream.
 * Usage: node scripts/perf/screens.ts --app rn --out DIR [--serial S] (README.md).
 */
import * as NodeChildProcess from "node:child_process";
import * as NodeFS from "node:fs";
import * as NodePath from "node:path";

import { perfApp } from "./apps.ts";

function arg(name: string, fallback?: string): string {
  const index = process.argv.indexOf(`--${name}`);
  const value = index >= 0 ? process.argv[index + 1] : undefined;
  if (value !== undefined) return value;
  if (fallback !== undefined) return fallback;
  throw new Error(`--${name} is required`);
}

const appName = arg("app");
const app = perfApp(appName);
const out = NodePath.resolve(arg("out"));
const serial = arg("serial", process.env.ANDROID_SERIAL ?? "");
const controlPort = Number(arg("control-port", "47732"));
NodeFS.mkdirSync(out, { recursive: true });
const sleep = (ms: number) => new Promise<void>((resolve) => setTimeout(resolve, ms));
const adbArgs = (args: ReadonlyArray<string>) => [...(serial ? ["-s", serial] : []), ...args];
const shell = (command: string) =>
  NodeChildProcess.spawnSync("adb", adbArgs(["shell", command]), { encoding: "utf8" }).stdout ?? "";
const control = async (path: string, method = "GET") =>
  (await fetch(`http://127.0.0.1:${controlPort}${path}`, { method })).json() as Promise<any>;
const open = (url: string) =>
  shell(`am start -W -a android.intent.action.VIEW -d '${url}' ${app.pkg}`);
function capture(name: string) {
  const result = NodeChildProcess.spawnSync("adb", adbArgs(["exec-out", "screencap", "-p"]), {
    maxBuffer: 64 * 1024 * 1024,
  });
  NodeFS.writeFileSync(NodePath.join(out, `${appName}-${name}.png`), result.stdout);
  console.log(`${appName}-${name}.png`);
}
function boundsOf(text: string): [number, number] | null {
  shell("uiautomator dump /data/local/tmp/perf-ui.xml >/dev/null 2>&1");
  const xml = shell("cat /data/local/tmp/perf-ui.xml");
  for (const node of xml.matchAll(/<node [^>]*>/g)) {
    if (!node[0].includes(text)) continue;
    const box = /bounds="\[(\d+),(\d+)\]\[(\d+),(\d+)\]"/.exec(node[0]);
    if (box)
      return [
        Math.round((Number(box[1]) + Number(box[3])) / 2),
        Math.round((Number(box[2]) + Number(box[4])) / 2),
      ];
  }
  return null;
}

async function main() {
  const info = await control("/info");
  NodeChildProcess.spawnSync("adb", adbArgs(["reverse", `tcp:${info.port}`, `tcp:${info.port}`]));
  const thread = (key: string) => app.threadLink(info.environmentId, info.threads[key]);
  shell(`am force-stop ${app.pkg}`);
  shell(`pm clear ${app.pkg}`);
  shell(`pm grant ${app.pkg} android.permission.POST_NOTIFICATIONS`);
  open(app.pairLink((await control("/pairing", "POST")).url));
  await sleep(12_000);
  shell(`am force-stop ${app.pkg}`);
  shell(`monkey -p ${app.pkg} -c android.intent.category.LAUNCHER 1 >/dev/null 2>&1`);
  await sleep(8_000);
  capture("thread-list");
  open(thread("short"));
  await sleep(4_000);
  capture("chat-latest");
  const [width, height] = (/(\d+)x(\d+)/.exec(shell("wm size")) ?? [0, "1264", "2780"])
    .slice(1)
    .map(Number);
  shell(`input swipe ${width! / 2} ${height! * 0.3} ${width! / 2} ${height! * 0.85} 400`);
  await sleep(1_500);
  shell(`input swipe ${width! / 2} ${height! * 0.3} ${width! / 2} ${height! * 0.85} 400`);
  await sleep(1_500);
  capture("chat-tools");
  shell(`input swipe ${width! / 2} ${height! * 0.85} ${width! / 2} ${height! * 0.2} 100`);
  shell(`input swipe ${width! / 2} ${height! * 0.85} ${width! / 2} ${height! * 0.2} 100`);
  await sleep(1_500);
  const composer = boundsOf("Ask anything") ?? [width! / 2, height! * 0.95];
  shell(`input tap ${composer[0]} ${composer[1]}`);
  await sleep(1_500);
  shell("input text 'Add%sa%sregression%stest%sfor%sthe%scache'");
  await sleep(1_500);
  capture("composer");
  shell("input keyevent KEYCODE_BACK");
  open(thread("stream"));
  await sleep(3_000);
  await control("/stream?bytes=20000&ms=25&chunk=24", "POST");
  await sleep(7_000);
  capture("streaming");
  for (let index = 0; index < 60; index++) {
    if ((await control("/stream-status")).settled) break;
    await sleep(1_000);
  }
  await sleep(1_500);
  capture("stream-done");
}

void main();
