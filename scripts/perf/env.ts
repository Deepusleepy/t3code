#!/usr/bin/env node
// @effect-diagnostics nodeBuiltinImport:off globalTimers:off globalDate:off globalConsole:off globalJsonInEffect:off - host-side perf fixture: owns a server subprocess, a sqlite seed and a control socket.
/**
 * Perf lab: one seeded T3 Code server plus an `evalbot` provider for the Android benchmark.
 * Usage: node scripts/perf/env.ts --base-dir DIR [--port 3773] [--control-port 7357].
 * Control socket on 127.0.0.1: GET /info, POST /pairing, POST /stream, GET /stream-status, POST /quit.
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
  ORCHESTRATION_PROTOCOL_VERSION,
  ProjectId,
  ProviderInstanceId,
  ThreadId,
  WsRpcGroup,
} from "@t3tools/contracts";
import * as Effect from "effect/Effect";
import * as Layer from "effect/Layer";
import * as Scope from "effect/Scope";
import { RpcClient, RpcSerialization } from "effect/rpc";
import { Socket } from "effect/socket";

import { assistantText, longMarkdown, userText } from "./fixtures.ts";

const REPO_ROOT = NodePath.resolve(import.meta.dirname, "../..");
const EVAL_INSTANCE = ProviderInstanceId.make("evalbot");
const EVAL_MODEL = "eval/scripted";
const MODEL_SELECTION = JSON.stringify({ instanceId: "evalbot", model: EVAL_MODEL });

export const PERF_THREADS = {
  short: "perf-short",
  rows400: "perf-rows-400",
  rows3000: "perf-rows-3000",
  markdown: "perf-markdown",
} as const;

function arg(name: string, fallback?: string): string {
  const index = process.argv.indexOf(`--${name}`);
  const value = index >= 0 ? process.argv[index + 1] : undefined;
  if (value !== undefined) return value;
  if (fallback !== undefined) return fallback;
  throw new Error(`--${name} is required`);
}

const sleep = (ms: number) => new Promise<void>((resolve) => setTimeout(resolve, ms));
const log = (message: string) => console.log(`[perf-env ${new Date().toISOString()}] ${message}`);

async function waitForPort(port: number, timeoutMs = 120_000) {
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

function runCli(baseDir: string, args: ReadonlyArray<string>): string {
  const result = NodeChildProcess.spawnSync(
    "node",
    ["apps/server/src/bin.ts", ...args, "--base-dir", baseDir],
    {
      cwd: REPO_ROOT,
      encoding: "utf8",
      env: { ...process.env, NO_COLOR: "1" },
    },
  );
  if (result.status !== 0) throw new Error(`bin.ts ${args.join(" ")} failed: ${result.stderr}`);
  return `${result.stdout}\n${result.stderr}`;
}

function writeScratch(baseDir: string) {
  NodeFS.rmSync(baseDir, { recursive: true, force: true });
  const workspace = NodePath.join(baseDir, "workspace/perf-app");
  const control = NodePath.join(baseDir, "control");
  const home = NodePath.join(baseDir, "home");
  for (const dir of [NodePath.join(baseDir, "userdata"), control, workspace, home])
    NodeFS.mkdirSync(dir, { recursive: true });
  NodeFS.writeFileSync(
    NodePath.join(workspace, "README.md"),
    "# perf app\n\nSeeded by scripts/perf.\n",
  );
  const git = (...args: string[]) =>
    NodeChildProcess.execFileSync("git", ["-C", workspace, ...args], { stdio: "ignore" });
  git("init", "-q", "-b", "main");
  git("add", "-A");
  git("-c", "user.name=perf", "-c", "user.email=perf@example.com", "commit", "-qm", "init");
  const launcher = NodePath.join(baseDir, "fx");
  NodeFS.writeFileSync(
    launcher,
    `#!/bin/sh\nexec node ${JSON.stringify(NodePath.join(import.meta.dirname, "fake-fx.ts"))} "$@"\n`,
    { mode: 0o755 },
  );
  NodeFS.writeFileSync(
    NodePath.join(baseDir, "userdata/settings.json"),
    JSON.stringify({
      providerInstances: {
        [EVAL_INSTANCE]: {
          driver: "fx",
          displayName: "Eval Bot",
          environment: [{ name: "T3_EVAL_FX_CONTROL_DIR", value: control }],
          config: { enabled: true, binaryPath: launcher },
        },
      },
    }),
  );
  return { workspace, home };
}

function startServer(baseDir: string, workspace: string, home: string, port: number) {
  const out = NodeFS.openSync(NodePath.join(baseDir, "server.log"), "a");
  const child = NodeChildProcess.spawn(
    "node",
    [
      "apps/server/src/bin.ts",
      "serve",
      "--host",
      "0.0.0.0",
      "--port",
      String(port),
      "--base-dir",
      baseDir,
      "--no-browser",
      "--log-level",
      "warn",
      workspace,
    ],
    { cwd: REPO_ROOT, stdio: ["ignore", out, out], env: { ...process.env, HOME: home } },
  );
  return child;
}

async function stopServer(child: NodeChildProcess.ChildProcess) {
  if (child.exitCode !== null) return;
  const exited = new Promise<void>((resolve) => child.once("exit", () => resolve()));
  child.kill("SIGTERM");
  const timer = setTimeout(() => child.kill("SIGKILL"), 15_000);
  await exited;
  clearTimeout(timer);
}

function tableNames(dbPath: string): Set<string> {
  try {
    const db = new NodeSqlite.DatabaseSync(dbPath, { readOnly: true });
    try {
      const rows = db
        .prepare("SELECT name FROM sqlite_master WHERE type = 'table'")
        .all() as Array<{ name: string }>;
      return new Set(rows.map((row) => row.name));
    } finally {
      db.close();
    }
  } catch {
    return new Set();
  }
}

async function waitForSchema(dbPath: string) {
  const needed = [
    "projection_threads",
    "projection_thread_messages",
    "projection_thread_sessions",
    "projection_projects",
  ];
  const deadline = Date.now() + 120_000;
  while (Date.now() < deadline) {
    const names = tableNames(dbPath);
    if (needed.every((name) => names.has(name))) return;
    await sleep(300);
  }
  throw new Error(`server did not migrate ${dbPath}`);
}

const iso = (ms: number) => new Date(ms).toISOString();

interface SeedThread {
  readonly id: string;
  readonly title: string;
  readonly minutesAgo: number;
  readonly messages: ReadonlyArray<{ readonly role: "user" | "assistant"; readonly text: string }>;
}

export function perfSeedThreads(): SeedThread[] {
  const pairs = (count: number, offset: number) =>
    Array.from({ length: count }, (_, turn) => [
      { role: "user" as const, text: userText(offset + turn) },
      { role: "assistant" as const, text: assistantText(offset + turn) },
    ]).flat();
  const threads: SeedThread[] = [
    { id: PERF_THREADS.short, title: "Short chat", minutesAgo: 2, messages: pairs(2, 1) },
    { id: PERF_THREADS.rows400, title: "400-row chat", minutesAgo: 4, messages: pairs(200, 100) },
    {
      id: PERF_THREADS.rows3000,
      title: "3000-row chat",
      minutesAgo: 6,
      messages: pairs(1500, 1000),
    },
    {
      id: PERF_THREADS.markdown,
      title: "Long markdown reply",
      minutesAgo: 8,
      messages: [
        { role: "user", text: "Write up the whole refactor with code, tables and lists." },
        { role: "assistant", text: longMarkdown(20_000) },
      ],
    },
  ];
  for (let index = 0; index < 26; index++) {
    threads.push({
      id: `perf-home-${String(index + 1).padStart(2, "0")}`,
      title: `Home thread ${index + 1}: ${userText(index + 500)
        .split(" ")
        .slice(0, 5)
        .join(" ")}`,
      minutesAgo: 15 + index * 37,
      messages: pairs(1 + (index % 3), 500 + index * 5),
    });
  }
  return threads;
}

function seedDatabase(dbPath: string, projectId: string, workspace: string, now: number) {
  const db = new NodeSqlite.DatabaseSync(dbPath, { timeout: 30_000 });
  const threads = perfSeedThreads();
  let messageCount = 0;
  try {
    db.exec("BEGIN IMMEDIATE");
    const insertThread = db.prepare(
      `INSERT INTO projection_threads (
        thread_id, project_id, title, model_selection_json, runtime_mode, interaction_mode,
        branch, worktree_path, latest_turn_id, latest_user_message_at, pending_approval_count,
        pending_user_input_count, has_actionable_proposed_plan, created_at, updated_at,
        archived_at, deleted_at, settled_override, settled_at, snoozed_until, snoozed_at
      ) VALUES (?, ?, ?, ?, 'full-access', 'default', 'main', ?, ?, ?, 0, 0, 0, ?, ?, NULL, NULL, NULL, NULL, NULL, NULL)`,
    );
    const insertSession = db.prepare(
      `INSERT INTO projection_thread_sessions (
        thread_id, status, provider_name, provider_instance_id, provider_session_id,
        provider_thread_id, runtime_mode, active_turn_id, last_error, updated_at
      ) VALUES (?, 'ready', 'Fx', 'evalbot', NULL, NULL, 'full-access', NULL, NULL, ?)`,
    );
    const insertMessage = db.prepare(
      `INSERT INTO projection_thread_messages (
        message_id, thread_id, turn_id, role, text, is_streaming, attachments_json,
        created_at, updated_at
      ) VALUES (?, ?, ?, ?, ?, 0, NULL, ?, ?)`,
    );
    for (const thread of threads) {
      const end = now - thread.minutesAgo * 60_000;
      // Ten seconds between messages, ending at the thread's update time.
      const start = end - thread.messages.length * 10_000;
      const lastTurn = `${thread.id}-turn-${Math.floor((thread.messages.length - 1) / 2)}`;
      insertThread.run(
        thread.id,
        projectId,
        thread.title,
        MODEL_SELECTION,
        workspace,
        lastTurn,
        iso(end - 10_000),
        iso(start - 60_000),
        iso(end),
      );
      insertSession.run(thread.id, iso(end));
      thread.messages.forEach((message, index) => {
        const at = iso(start + (index + 1) * 10_000);
        insertMessage.run(
          `${thread.id}-m${String(index).padStart(5, "0")}`,
          thread.id,
          `${thread.id}-turn-${Math.floor(index / 2)}`,
          message.role,
          message.text,
          at,
          at,
        );
        messageCount += 1;
      });
    }
    db.exec("COMMIT");
  } catch (error) {
    try {
      db.exec("ROLLBACK");
    } catch {}
    throw error;
  } finally {
    db.close();
  }
  return { threadCount: threads.length, messageCount };
}

function pendingLegacyImports(dbPath: string): number | null {
  try {
    const db = new NodeSqlite.DatabaseSync(dbPath, { readOnly: true, timeout: 5_000 });
    try {
      const row = db
        .prepare(
          "SELECT COUNT(*) AS count FROM orchestration_v2_legacy_imports WHERE transcript_imported_at IS NULL",
        )
        .get() as { count: number };
      const all = db
        .prepare("SELECT COUNT(*) AS count FROM orchestration_v2_legacy_imports")
        .get() as { count: number };
      return all.count === 0 ? null : row.count;
    } finally {
      db.close();
    }
  } catch {
    return null;
  }
}

async function main() {
  const baseDir = NodePath.resolve(arg("base-dir"));
  const port = Number(arg("port", "3773"));
  const controlPort = Number(arg("control-port", "7357"));
  const deviceHost = arg("device-host", "10.0.2.2");
  const dbPath = NodePath.join(baseDir, "userdata", "statev2.sqlite");

  const { workspace, home } = writeScratch(baseDir);
  log(`starting server on ${port} (base ${baseDir})`);
  let server = startServer(baseDir, workspace, home, port);
  await waitForPort(port);
  await waitForSchema(dbPath);
  const origin = `http://127.0.0.1:${port}`;
  const token = runCli(baseDir, ["auth", "session", "issue", "--token-only"])
    .split("\n")
    .map((line) => line.trim())
    .filter(Boolean)
    .at(-1)!;
  const headers = {
    authorization: `Bearer ${token}`,
    "content-type": "application/json",
    "x-t3-orchestration-protocol": String(ORCHESTRATION_PROTOCOL_VERSION),
  };
  const projectId = ProjectId.make(crypto.randomUUID());
  const created = await fetch(`${origin}/api/projects/mutate`, {
    method: "POST",
    headers,
    body: JSON.stringify({
      type: "project.create",
      commandId: crypto.randomUUID(),
      projectId,
      title: "perf-app",
      workspaceRoot: workspace,
    }),
  });
  if (!created.ok)
    throw new Error(`project.create failed: ${created.status} ${await created.text()}`);
  // Let the project projection land before the restart.
  await sleep(1_500);
  await stopServer(server);

  const seeded = seedDatabase(dbPath, projectId, workspace, Date.now());
  log(`seeded ${seeded.threadCount} threads, ${seeded.messageCount} messages`);
  server = startServer(baseDir, workspace, home, port);
  await waitForPort(port);
  {
    const deadline = Date.now() + 300_000;
    for (;;) {
      const pending = pendingLegacyImports(dbPath);
      if (pending === 0) break;
      if (Date.now() > deadline) throw new Error(`legacy import still pending: ${pending}`);
      await sleep(1_000);
    }
  }
  log("legacy transcripts imported");
  const environmentId = String(
    (
      (await (await fetch(`${origin}/.well-known/t3/environment`, { headers })).json()) as {
        environmentId: string;
      }
    ).environmentId,
  );

  // RPC client, as scripts/mobile-behavior/environment.ts builds it.
  const scope = Effect.runSync(Scope.make());
  const ticket = (await (
    await fetch(`${origin}/api/auth/websocket-ticket`, { method: "POST", headers })
  ).json()) as { ticket: string };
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
  const projection = (threadId: string) =>
    Effect.runPromise(
      client["orchestration.getThreadProjection"]({ threadId: ThreadId.make(threadId) }),
    );
  const settled = async (threadId: string, timeoutMs = 120_000) => {
    const deadline = Date.now() + timeoutMs;
    for (;;) {
      const value = await projection(threadId);
      if (
        value.runs.length > 0 &&
        value.runs.every((run) =>
          ["completed", "failed", "interrupted", "cancelled"].includes(run.status),
        )
      )
        return value;
      if (Date.now() > deadline) throw new Error(`thread ${threadId} never settled`);
      await sleep(250);
    }
  };

  const streamThreadId = ThreadId.make(crypto.randomUUID());
  await Effect.runPromise(
    client["orchestration.launchThread"]({
      commandId: CommandId.make(crypto.randomUUID()),
      threadId: streamThreadId,
      projectId,
      title: "Streaming chat",
      modelSelection: { instanceId: EVAL_INSTANCE, model: EVAL_MODEL },
      runtimeMode: "full-access",
      interactionMode: "default",
      workspaceStrategy: { type: "root" },
      initialMessage: { text: "Say hello. [[eval:md:1500:0:400]]", attachments: [] },
    }),
  );
  await settled(streamThreadId);
  log(`stream thread ${streamThreadId} ready`);

  const counts: Record<string, number> = {};
  for (const [key, id] of Object.entries(PERF_THREADS)) {
    // Opening each projection also makes sure its transcript is imported before any device asks.
    const value = await projection(id);
    counts[key] = value.messages.length;
  }
  counts.stream = (await projection(streamThreadId)).messages.length;
  const info = {
    environmentId,
    origin,
    port,
    projectId,
    threads: { ...PERF_THREADS, stream: streamThreadId },
    messageCounts: counts,
  };
  log(`ready ${JSON.stringify(info)}`);
  NodeFS.writeFileSync(NodePath.join(baseDir, "info.json"), JSON.stringify(info, null, 2));

  let streamCount = 0;
  const control = NodeHttp.createServer(async (request, response) => {
    const url = new URL(request.url ?? "/", "http://127.0.0.1");
    const reply = (status: number, body: unknown) => {
      response.writeHead(status, { "content-type": "application/json" });
      response.end(JSON.stringify(body));
    };
    try {
      if (url.pathname === "/info") return reply(200, info);
      if (url.pathname === "/pairing" && request.method === "POST") {
        const out = runCli(baseDir, [
          "auth",
          "pairing",
          "create",
          "--base-url",
          `http://${deviceHost}:${port}`,
          "--ttl",
          "30m",
          "--label",
          "perf-lab",
        ]);
        const pairing = /Pair URL:\s*(\S+)/.exec(out)?.[1];
        if (!pairing) return reply(500, { error: "no pairing url", out });
        return reply(200, { url: pairing });
      }
      if (url.pathname === "/stream" && request.method === "POST") {
        const ms = Number(url.searchParams.get("ms") ?? "25");
        const chunk = Number(url.searchParams.get("chunk") ?? "24");
        const bytes = Number(url.searchParams.get("bytes") ?? "20000");
        streamCount += 1;
        await Effect.runPromise(
          client["orchestration.dispatchCommand"]({
            type: "message.dispatch",
            commandId: CommandId.make(crypto.randomUUID()),
            threadId: streamThreadId,
            messageId: MessageId.make(crypto.randomUUID()),
            text: `Stream ${streamCount}. [[eval:md:${bytes}:${ms}:${chunk}]]`,
            attachments: [],
            dispatchMode: { type: "queue_after_active" },
            createdBy: "user",
            creationSource: "server",
          }),
        );
        return reply(200, { started: streamCount });
      }
      if (url.pathname === "/stream-status") {
        const value = await projection(streamThreadId);
        const done = value.runs.every((run) =>
          ["completed", "failed", "interrupted", "cancelled"].includes(run.status),
        );
        return reply(200, {
          settled: done,
          runs: value.runs.length,
          messages: value.messages.length,
        });
      }
      if (url.pathname === "/quit") {
        reply(200, { ok: true });
        await stopServer(server);
        process.exit(0);
      }
      return reply(404, { error: "not found" });
    } catch (error) {
      return reply(500, { error: String(error) });
    }
  });
  control.listen(controlPort, "127.0.0.1", () => log(`control on 127.0.0.1:${controlPort}`));
  const shutdown = async () => {
    await stopServer(server);
    process.exit(0);
  };
  process.on("SIGTERM", shutdown);
  process.on("SIGINT", shutdown);
}

if (import.meta.main) {
  main().catch((error) => {
    console.error(error);
    process.exit(1);
  });
}
