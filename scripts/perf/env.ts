#!/usr/bin/env node
// oxlint-disable effecttsgo/node-builtin-import, effecttsgo/global-timers, effecttsgo/global-date, effecttsgo/global-console, effecttsgo/global-fetch, effecttsgo/crypto-random-uuid -- host-side benchmark fixture: owns a server subprocess, a seeded copy of its state and a control socket.
/**
 * Seeded T3 Code server for the Android benchmark (`evalbot` = fake-fx.ts). The first run seeds
 * through the real dispatch path and keeps a template copy; later runs restore it.
 * Usage and control endpoints: scripts/perf/README.md.
 */
import * as NodeChildProcess from "node:child_process";
import * as NodeFS from "node:fs";
import * as NodeHttp from "node:http";
import * as NodeNet from "node:net";
import * as NodePath from "node:path";
import * as NodeSqlite from "node:sqlite";

import * as NodeWS from "@effect/platform-node/NodeWS";
import {
  CommandId,
  MessageId,
  ORCHESTRATION_PROTOCOL_HEADER,
  ORCHESTRATION_PROTOCOL_VERSION,
  ProjectId,
  ProviderInstanceId,
  ThreadId,
  WsRpcGroup,
} from "@t3tools/contracts";
import * as Effect from "effect/Effect";
import * as Exit from "effect/Exit";
import * as Layer from "effect/Layer";
import * as Scope from "effect/Scope";
import { RpcClient, RpcSerialization } from "effect/rpc";
import { Socket } from "effect/socket";

import { userText } from "./fixtures.ts";
import { findFreePort, startWsTapProxy, type WsTapProxy } from "./ws-tap.ts";

export const REPO_ROOT = NodePath.resolve(
  process.env.PERF_SERVER_REPO ?? NodePath.join(import.meta.dirname, "../.."),
);
export const EVAL_INSTANCE = ProviderInstanceId.make("evalbot");
const EVAL_MODEL = "eval/scripted";
const FIXTURE_VERSION = "2026-12-16.1";

export const PERF_THREADS = {
  short: "perf-4",
  rows400: "perf-400",
  rows3000: "perf-3000",
  stream: "perf-stream",
  longReplies: "perf-long-replies",
} as const;

interface SeedThread {
  readonly id: string;
  readonly title: string;
  readonly prompts: ReadonlyArray<string>;
}

const turnsOf = (count: number, offset: number) =>
  Array.from({ length: count }, (_, turn) => userText(offset + turn));

const LONG_REPLY_SIZES = [5_000, 8_000, 12_000, 16_000, 20_000] as const;

export function perfSeedThreads(): SeedThread[] {
  const home = Array.from({ length: 26 }, (_, index) => ({
    id: `perf-home-${String(index + 1).padStart(2, "0")}`,
    title: `Home thread ${index + 1}: ${userText(index + 500)
      .split(" ")
      .slice(0, 5)
      .join(" ")}`,
    prompts: turnsOf(1 + (index % 3), 500 + index * 5),
  }));
  const longPrompts = Array.from({ length: 20 }, (_, turn) => {
    const bytes = LONG_REPLY_SIZES[turn % LONG_REPLY_SIZES.length]!;
    return `${userText(4000 + turn)} [[eval:md:${bytes}:0:20000]]`;
  });
  return [
    ...home.toReversed(),
    { id: PERF_THREADS.longReplies, title: "Long markdown replies", prompts: longPrompts },
    { id: PERF_THREADS.rows3000, title: "3000-message chat", prompts: turnsOf(1500, 1000) },
    { id: PERF_THREADS.rows400, title: "400-message chat", prompts: turnsOf(200, 100) },
    { id: PERF_THREADS.stream, title: "Streaming chat", prompts: [userText(7)] },
    {
      id: PERF_THREADS.short,
      title: "Short chat with tools",
      prompts: [`${userText(1)} [[eval:work]]`, userText(2)],
    },
  ];
}

export function arg(name: string, fallback?: string): string {
  const index = process.argv.indexOf(`--${name}`);
  const value = index >= 0 ? process.argv[index + 1] : undefined;
  if (value !== undefined) return value;
  if (fallback !== undefined) return fallback;
  throw new Error(`--${name} is required`);
}

export const sleep = (ms: number) => new Promise<void>((resolve) => setTimeout(resolve, ms));
export const log = (message: string) =>
  console.log(`[perf-env ${new Date().toISOString()}] ${message}`);

export async function waitForPort(port: number, timeoutMs = 120_000) {
  const deadline = Date.now() + timeoutMs;
  while (Date.now() < deadline) {
    const open = await new Promise<boolean>((resolve) => {
      const socket = NodeNet.connect(port, "127.0.0.1");
      socket.once("connect", () => (socket.destroy(), resolve(true)));
      socket.once("error", () => resolve(false));
    });
    if (open) return;
    await sleep(300);
  }
  throw new Error(`server never listened on ${port}`);
}

export async function assertPortFree(port: number) {
  const inUse = await new Promise<boolean>((resolve) => {
    const socket = NodeNet.connect(port, "127.0.0.1");
    socket.once("connect", () => (socket.destroy(), resolve(true)));
    socket.once("error", () => resolve(false));
  });
  if (inUse) throw new Error(`port ${port} is already in use; pick another with --port`);
}

export function runCli(baseDir: string, args: ReadonlyArray<string>): string {
  const result = NodeChildProcess.spawnSync(
    "node",
    ["apps/server/src/bin.ts", ...args, "--base-dir", baseDir],
    { cwd: REPO_ROOT, encoding: "utf8", env: { ...process.env, NO_COLOR: "1" } },
  );
  if (result.status !== 0) throw new Error(`bin.ts ${args.join(" ")} failed: ${result.stderr}`);
  return `${result.stdout}\n${result.stderr}`;
}

export function writeScratch(baseDir: string) {
  NodeFS.rmSync(baseDir, { recursive: true, force: true });
  const workspace = NodePath.join(baseDir, "workspace/perf-app");
  for (const dir of [NodePath.join(baseDir, "userdata"), workspace, NodePath.join(baseDir, "home")])
    NodeFS.mkdirSync(dir, { recursive: true });
  NodeFS.writeFileSync(NodePath.join(workspace, "README.md"), "# perf app\n");
  const git = (...args: string[]) =>
    NodeChildProcess.execFileSync("git", ["-C", workspace, ...args], { stdio: "ignore" });
  git("init", "-q", "-b", "main");
  git("add", "-A");
  git("-c", "user.name=perf", "-c", "user.email=perf@example.com", "commit", "-qm", "init");
  NodeFS.writeFileSync(
    NodePath.join(baseDir, "fx"),
    `#!/bin/sh\nexec node ${JSON.stringify(NodePath.join(import.meta.dirname, "fake-fx.ts"))} "$@"\n`,
    { mode: 0o755 },
  );
  writeSettings(baseDir);
}

export function writeSettings(baseDir: string) {
  NodeFS.writeFileSync(
    NodePath.join(baseDir, "userdata/settings.json"),
    JSON.stringify({
      environmentName: "Perf server",
      providerInstances: {
        [EVAL_INSTANCE]: {
          driver: "fx",
          displayName: "Eval Bot",
          config: { enabled: true, binaryPath: NodePath.join(baseDir, "fx") },
        },
      },
    }),
  );
}

const liveServers = new Set<NodeChildProcess.ChildProcess>();
let activeProxy: WsTapProxy | null = null;
const stopAllAndExit = async () => {
  await activeProxy?.close().catch(() => {});
  await Promise.all([...liveServers].map(stopServer));
  process.exit(0);
};

export function startServer(baseDir: string, port: number) {
  const out = NodeFS.openSync(NodePath.join(baseDir, "server.log"), "a");
  const child = NodeChildProcess.spawn(
    "node",
    [
      "apps/server/src/bin.ts",
      "serve",
      "--host",
      "127.0.0.1",
      "--port",
      String(port),
      "--base-dir",
      baseDir,
      "--no-browser",
      "--log-level",
      "warn",
      NodePath.join(baseDir, "workspace/perf-app"),
    ],
    {
      cwd: REPO_ROOT,
      stdio: ["ignore", out, out],
      env: { ...process.env, HOME: NodePath.join(baseDir, "home") },
    },
  );
  liveServers.add(child);
  child.once("exit", () => liveServers.delete(child));
  return child;
}

export async function stopServer(child: NodeChildProcess.ChildProcess) {
  if (child.exitCode !== null) return;
  const exited = new Promise<void>((resolve) => child.once("exit", () => resolve()));
  child.kill("SIGTERM");
  const timer = setTimeout(() => child.kill("SIGKILL"), 15_000);
  await exited;
  clearTimeout(timer);
}

/** Counts from the server's own tables; the projection RPC returns a bounded window of messages. */
function storedCounts(baseDir: string, threadId: string) {
  const db = new NodeSqlite.DatabaseSync(NodePath.join(baseDir, "userdata/statev2.sqlite"), {
    readOnly: true,
    timeout: 10_000,
  });
  try {
    const one = (sql: string) => (db.prepare(sql).get(threadId) as { n: number }).n;
    return {
      messages: one(
        "SELECT COUNT(*) AS n FROM orchestration_v2_projection_messages WHERE thread_id = ?",
      ),
      runs: one("SELECT COUNT(*) AS n FROM orchestration_v2_projection_runs WHERE thread_id = ?"),
      openRuns: one(
        "SELECT COUNT(*) AS n FROM orchestration_v2_projection_runs WHERE thread_id = ? AND status NOT IN ('completed', 'failed', 'interrupted', 'cancelled')",
      ),
    };
  } finally {
    db.close();
  }
}

const isSettled = (runs: ReadonlyArray<{ readonly status: string }>) =>
  runs.every((run) => ["completed", "failed", "interrupted", "cancelled"].includes(run.status));

export async function connect(baseDir: string, port: number) {
  const origin = `http://127.0.0.1:${port}`;
  const servingDeadline = Date.now() + 120_000;
  while (
    (await fetch(`${origin}/.well-known/t3/environment`)).status === 503 &&
    Date.now() < servingDeadline
  )
    await sleep(500);
  const token = runCli(baseDir, ["auth", "session", "issue", "--token-only"])
    .split("\n")
    .map((line) => line.trim())
    .filter(Boolean)
    .at(-1)!;
  const headers = {
    authorization: `Bearer ${token}`,
    "content-type": "application/json",
    [ORCHESTRATION_PROTOCOL_HEADER]: String(ORCHESTRATION_PROTOCOL_VERSION),
  };
  const ticket = (await (
    await fetch(`${origin}/api/auth/websocket-ticket`, { method: "POST", headers })
  ).json()) as { ticket: string };
  const scope = Scope.makeUnsafe();
  const client = await Effect.runPromise(
    Effect.gen(function* () {
      const protocol = yield* Layer.build(
        RpcClient.layerProtocolSocket().pipe(
          Layer.provide(
            Socket.layerWebSocket(
              `${origin.replace(/^http/, "ws")}/ws?orchestrationProtocol=${ORCHESTRATION_PROTOCOL_VERSION}&wsTicket=${encodeURIComponent(ticket.ticket)}`,
            ),
          ),
          Layer.provide(RpcSerialization.layerJson),
          Layer.provide(NodeWS.layerWebSocketConstructor),
        ),
      );
      return yield* RpcClient.make(WsRpcGroup).pipe(Effect.provideContext(protocol));
    }).pipe(Scope.provide(scope)),
  );
  const environmentId = (
    (await (await fetch(`${origin}/.well-known/t3/environment`, { headers })).json()) as {
      environmentId: string;
    }
  ).environmentId;
  const projection = (threadId: string) =>
    Effect.runPromise(
      client["orchestration.getThreadProjection"]({ threadId: ThreadId.make(threadId) }),
    );
  const launch = (projectId: string, threadId: string, title: string, prompt: string) =>
    Effect.runPromise(
      client["orchestration.launchThread"]({
        commandId: CommandId.make(crypto.randomUUID()),
        threadId: ThreadId.make(threadId),
        projectId: ProjectId.make(projectId),
        title,
        modelSelection: { instanceId: EVAL_INSTANCE, model: EVAL_MODEL },
        runtimeMode: "full-access",
        interactionMode: "default",
        workspaceStrategy: { type: "root" },
        initialMessage: { text: prompt, attachments: [] },
      }),
    );
  const dispatch = (command: Parameters<(typeof client)["orchestration.dispatchCommand"]>[0]) =>
    Effect.runPromise(client["orchestration.dispatchCommand"](command));
  const send = (threadId: string, text: string) =>
    Effect.runPromise(
      client["orchestration.dispatchCommand"]({
        type: "message.dispatch",
        commandId: CommandId.make(crypto.randomUUID()),
        threadId: ThreadId.make(threadId),
        messageId: MessageId.make(crypto.randomUUID()),
        text,
        attachments: [],
        dispatchMode: { type: "queue_after_active" },
        createdBy: "user",
        creationSource: "server",
      }),
    );
  const settledWith = async (threadId: string, messages: number, timeoutMs = 900_000) => {
    const deadline = Date.now() + timeoutMs;
    for (;;) {
      const stored = storedCounts(baseDir, threadId);
      if (stored.messages >= messages && stored.runs > 0 && stored.openRuns === 0) return stored;
      if (Date.now() > deadline)
        throw new Error(`${threadId} has ${stored.messages}/${messages} messages`);
      await sleep(500);
    }
  };
  return { origin, headers, environmentId, projection, launch, dispatch, send, settledWith, scope };
}

async function seed(baseDir: string, port: number) {
  writeScratch(baseDir);
  const server = startServer(baseDir, port);
  await waitForPort(port);
  const api = await connect(baseDir, port);
  const projectId = crypto.randomUUID();
  const createBody = JSON.stringify({
    type: "project.create",
    commandId: crypto.randomUUID(),
    projectId,
    title: "perf-app",
    workspaceRoot: NodePath.join(baseDir, "workspace/perf-app"),
  });
  const startingDeadline = Date.now() + 120_000;
  let created = await fetch(`${api.origin}/api/projects/mutate`, {
    method: "POST",
    headers: api.headers,
    body: createBody,
  });
  while (created.status === 503 && Date.now() < startingDeadline) {
    await created.text();
    await sleep(500);
    created = await fetch(`${api.origin}/api/projects/mutate`, {
      method: "POST",
      headers: api.headers,
      body: createBody,
    });
  }
  if (!created.ok) throw new Error(`project.create: ${created.status} ${await created.text()}`);
  for (const thread of perfSeedThreads()) {
    const started = Date.now();
    await api.launch(projectId, thread.id, thread.title, thread.prompts[0]!);
    for (const prompt of thread.prompts.slice(1)) await api.send(thread.id, prompt);
    await api.settledWith(thread.id, thread.prompts.length * 2);
    log(`seeded ${thread.id}: ${thread.prompts.length * 2} messages in ${Date.now() - started} ms`);
  }
  await Effect.runPromise(Scope.close(api.scope, Exit.void));
  await stopServer(server);
  NodeFS.writeFileSync(
    NodePath.join(baseDir, "fixture.json"),
    JSON.stringify({ version: FIXTURE_VERSION, projectId }),
  );
}

async function main() {
  const baseDir = NodePath.resolve(arg("base-dir"));
  const port = Number(arg("port", "47731"));
  const controlPort = Number(arg("control-port", "47732"));
  const deviceOrigin = arg("device-origin", `http://127.0.0.1:${port}`);
  if ([3773, 7357].includes(port) || [3773, 7357].includes(controlPort))
    throw new Error("ports 3773 and 7357 belong to the live T3 Code app");
  await assertPortFree(port);
  await assertPortFree(controlPort);
  const template = `${baseDir}.template`;
  const templateVersion = (() => {
    try {
      return JSON.parse(NodeFS.readFileSync(NodePath.join(template, "fixture.json"), "utf8"))
        .version as string;
    } catch {
      return null;
    }
  })();
  if (templateVersion !== FIXTURE_VERSION) {
    log(`seeding a new template (${FIXTURE_VERSION}) at ${template}`);
    const started = Date.now();
    await seed(baseDir, port);
    NodeFS.rmSync(template, { recursive: true, force: true });
    NodeFS.cpSync(baseDir, template, { recursive: true });
    log(`template ready in ${Math.round((Date.now() - started) / 1000)} s`);
  }
  NodeFS.rmSync(baseDir, { recursive: true, force: true });
  NodeFS.cpSync(template, baseDir, { recursive: true });
  writeSettings(baseDir);
  const { projectId } = JSON.parse(
    NodeFS.readFileSync(NodePath.join(baseDir, "fixture.json"), "utf8"),
  ) as { projectId: string };

  const internalPort = await findFreePort();
  const server = startServer(baseDir, internalPort);
  await waitForPort(internalPort);
  const proxy = await startWsTapProxy(port, internalPort);
  activeProxy = proxy;
  const api = await connect(baseDir, internalPort);
  const counts: Record<string, number> = {};
  for (const [key, id] of Object.entries(PERF_THREADS))
    counts[key] = storedCounts(baseDir, id).messages;
  const info = {
    fixtureVersion: FIXTURE_VERSION,
    environmentId: api.environmentId,
    origin: `http://127.0.0.1:${port}`,
    internalOrigin: api.origin,
    deviceOrigin,
    port,
    internalPort,
    projectId,
    threads: PERF_THREADS,
    messageCounts: counts,
  };
  NodeFS.writeFileSync(NodePath.join(baseDir, "info.json"), JSON.stringify(info, null, 2));
  log(`ready ${JSON.stringify(info)}`);

  let streamCount = 0;
  let liveCount = 0;
  let mutateCount = 0;
  const control = NodeHttp.createServer(async (request, response) => {
    const url = new URL(request.url ?? "/", "http://127.0.0.1");
    const reply = (status: number, body: unknown) => {
      response.writeHead(status, { "content-type": "application/json" });
      response.end(JSON.stringify(body));
    };
    try {
      if (url.pathname === "/info") return reply(200, info);
      if (url.pathname === "/ws-events" && request.method === "GET") {
        const since = Number(url.searchParams.get("since") ?? "0");
        return reply(200, { seq: proxy.seq(), events: proxy.events(since) });
      }
      if (url.pathname === "/ws-events/reset" && request.method === "POST") {
        return reply(200, { ok: true, seq: proxy.reset() });
      }
      if (url.pathname === "/pairing" && request.method === "POST") {
        const out = runCli(baseDir, [
          "auth",
          "pairing",
          "create",
          "--base-url",
          deviceOrigin,
          "--ttl",
          "30m",
          "--label",
          "perf-harness",
        ]);
        const pairing = /Pair URL:\s*(\S+)/.exec(out)?.[1];
        if (!pairing) return reply(500, { error: "no pairing url", out });
        return reply(200, { url: pairing });
      }
      if (url.pathname === "/mutate-thread" && request.method === "POST") {
        const key = url.searchParams.get("thread") ?? "rows3000";
        const threadId = key in PERF_THREADS ? PERF_THREADS[key as keyof typeof PERF_THREADS] : key;
        mutateCount += 1;
        const sentinel = `Stale sentinel ${mutateCount}`;
        const before = storedCounts(baseDir, threadId).messages;
        await api.send(
          threadId,
          `${sentinel}: ${userText(8000 + mutateCount)} [[eval:sentinel:${sentinel}]]`,
        );
        await api.settledWith(threadId, before + 2, 60_000);
        return reply(200, { threadId, sentinel, messages: before + 2 });
      }
      if (url.pathname === "/stream" && request.method === "POST") {
        const ms = Number(url.searchParams.get("ms") ?? "25");
        const chunk = Number(url.searchParams.get("chunk") ?? "24");
        const bytes = Number(url.searchParams.get("bytes") ?? "20000");
        streamCount += 1;
        await api.send(
          PERF_THREADS.stream,
          `Stream ${streamCount}. [[eval:md:${bytes}:${ms}:${chunk}]]`,
        );
        return reply(200, { started: streamCount });
      }
      if (url.pathname === "/stream-status") {
        const value = await api.projection(PERF_THREADS.stream);
        return reply(200, {
          settled: isSettled(value.runs),
          runs: value.runs.length,
          messages: value.messages.length,
        });
      }
      if (url.pathname === "/live" && request.method === "POST") {
        liveCount += 1;
        const threadId = `perf-live-${Date.now()}`;
        await api.launch(
          projectId,
          threadId,
          `Live update ${liveCount}`,
          userText(9000 + liveCount),
        );
        await api.settledWith(threadId, 2, 60_000);
        return reply(200, { threadId, title: `Live update ${liveCount}` });
      }
      if (url.pathname === "/quit") {
        reply(200, { ok: true });
        await proxy.close().catch(() => {});
        await stopServer(server);
        process.exit(0);
      }
      return reply(404, { error: "not found" });
    } catch (error) {
      return reply(500, { error: String(error) });
    }
  });
  control.listen(controlPort, "127.0.0.1", () => log(`control on 127.0.0.1:${controlPort}`));
}

if (import.meta.main) {
  process.on("SIGTERM", stopAllAndExit);
  process.on("SIGINT", stopAllAndExit);
  main().catch((error) => {
    console.error(error);
    process.exit(1);
  });
}
