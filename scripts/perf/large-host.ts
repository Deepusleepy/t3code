#!/usr/bin/env node
// oxlint-disable effecttsgo/node-builtin-import, effecttsgo/global-date, effecttsgo/global-console, effecttsgo/global-fetch, effecttsgo/crypto-random-uuid -- host-side benchmark fixture: owns server subprocesses, their proxies and a control socket.
/**
 * The large invented host for time-to-current runs, and a second host for the runs with a slow one.
 * `create` builds the template once, `run` serves a throwaway copy of it, `remove` deletes both.
 * PERF_SERVER_REPO names the checkout whose server runs. Endpoints: scripts/perf/README.md.
 */
import * as NodeChildProcess from "node:child_process";
import * as NodeFS from "node:fs";
import * as NodeHttp from "node:http";
import * as NodePath from "node:path";
import * as NodeSqlite from "node:sqlite";

import { CommandId, ThreadId } from "@t3tools/contracts";
import * as Effect from "effect/Effect";
import * as Exit from "effect/Exit";
import * as Scope from "effect/Scope";

import { markName } from "./current.ts";
import {
  arg,
  assertPortFree,
  connect,
  log,
  runCli,
  sleep,
  startServer,
  stopServer,
  waitForPort,
  writeScratch,
  writeSettings,
} from "./env.ts";
import { userText } from "./fixtures.ts";
import { freeBytes, growDatabase, LARGE_THREADS, MODEL_THREADS } from "./large-fixture.ts";
import { findFreePort, startWsTapProxy, type WsTapProxy } from "./ws-tap.ts";

const FIXTURE_VERSION = "2026-12-22.1";
const LIVE_PORTS = [3773, 7357];
const SPARE_BYTES = 40e9;

const databaseOf = (baseDir: string) => NodePath.join(baseDir, "userdata/statev2.sqlite");
const templateOf = (baseDir: string) => `${baseDir}.template`;

interface Fixture {
  readonly version: string;
  readonly projectId: string;
  readonly threads: number;
  readonly events: number;
  readonly bytes: number;
}

function fixtureOf(directory: string): Fixture | null {
  const file = NodePath.join(directory, "fixture.json");
  return NodeFS.existsSync(file)
    ? (JSON.parse(NodeFS.readFileSync(file, "utf8")) as Fixture)
    : null;
}

/** APFS copies share their blocks, so a throwaway copy of gigabytes takes no time and no room. */
function copyOnWrite(from: string, to: string) {
  NodeFS.rmSync(to, { recursive: true, force: true });
  NodeChildProcess.execFileSync("cp", ["-cRp", from, to]);
}

type Api = Awaited<ReturnType<typeof connect>>;

async function createProject(api: Api, baseDir: string) {
  const projectId = crypto.randomUUID();
  const body = JSON.stringify({
    type: "project.create",
    commandId: crypto.randomUUID(),
    projectId,
    title: "perf-app",
    workspaceRoot: NodePath.join(baseDir, "workspace/perf-app"),
  });
  for (let attempt = 0; attempt < 240; attempt++) {
    const created = await fetch(`${api.origin}/api/projects/mutate`, {
      method: "POST",
      headers: api.headers,
      body,
    });
    if (created.ok) return projectId;
    const text = await created.text();
    if (created.status !== 503) throw new Error(`project.create: ${created.status} ${text}`);
    await sleep(500);
  }
  throw new Error("the server never took the project");
}

async function create(baseDir: string, scale: number) {
  const template = templateOf(baseDir);
  if (fixtureOf(template)?.version === FIXTURE_VERSION)
    return log(`template is ready at ${template}`);
  if (freeBytes(baseDir) < SPARE_BYTES)
    throw new Error(`less than ${SPARE_BYTES / 1e9} GB free; not creating a large database`);
  const started = Date.now();
  NodeFS.rmSync(template, { recursive: true, force: true });
  writeScratch(baseDir);
  const port = await findFreePort();
  const server = startServer(baseDir, port);
  await waitForPort(port);
  const api = await connect(baseDir, port);
  const projectId = await createProject(api, baseDir);
  for (const thread of MODEL_THREADS) {
    await api.launch(projectId, thread.id, thread.title, thread.prompts[0]!);
    for (const prompt of thread.prompts.slice(1)) await api.send(thread.id, prompt);
    await api.settledWith(thread.id, thread.prompts.length * 2);
    log(`wrote ${thread.id} at ${Math.round((Date.now() - started) / 1000)} s`);
  }
  await Effect.runPromise(Scope.close(api.scope, Exit.void));
  await stopServer(server);
  const size = growDatabase(databaseOf(baseDir), projectId, scale);
  NodeFS.writeFileSync(
    NodePath.join(baseDir, "fixture.json"),
    JSON.stringify({ version: FIXTURE_VERSION, projectId, ...size } satisfies Fixture),
  );
  NodeFS.renameSync(baseDir, template);
  log(
    `template ready in ${Math.round((Date.now() - started) / 1000)} s: ${size.threads} threads, ${size.events} events, ${(size.bytes / 1e9).toFixed(2)} GB`,
  );
}

export interface HostMessage {
  readonly id: string;
  readonly length: number;
  readonly digest: string;
  /** A finished turn folds its steps away and leaves its prompt and its last reply. */
  readonly stands: boolean;
}

class Host {
  private server: NodeChildProcess.ChildProcess | null = null;
  private api: Api | null = null;
  private reader: NodeSqlite.DatabaseSync | null = null;

  readonly baseDir: string;
  readonly port: number;
  readonly proxy: WsTapProxy;
  private readonly internalPort: number;

  private constructor(baseDir: string, port: number, internalPort: number, proxy: WsTapProxy) {
    this.baseDir = baseDir;
    this.port = port;
    this.internalPort = internalPort;
    this.proxy = proxy;
  }

  /** [hosts] owns the new one before anything of it runs, so a failed start is closed too. */
  static async start(
    hosts: Host[],
    template: string,
    baseDir: string,
    port: number,
    environmentId?: string,
  ) {
    copyOnWrite(template, baseDir);
    if (environmentId)
      NodeFS.writeFileSync(NodePath.join(baseDir, "userdata/environment-id"), environmentId);
    writeSettings(baseDir);
    const internalPort = await findFreePort();
    const host = new Host(baseDir, port, internalPort, await startWsTapProxy(port, internalPort));
    hosts.push(host);
    await host.serve();
    return host;
  }

  async serve() {
    this.server = startServer(this.baseDir, this.internalPort);
    await waitForPort(this.internalPort);
    this.api = await connect(this.baseDir, this.internalPort);
  }

  get dispatch(): Api {
    return this.api!;
  }

  private get db() {
    return (this.reader ??= new NodeSqlite.DatabaseSync(databaseOf(this.baseDir), {
      readOnly: true,
      timeout: 10_000,
    }));
  }

  async stopServing() {
    if (this.api) await Effect.runPromise(Scope.close(this.api.scope, Exit.void)).catch(() => {});
    if (this.server) await stopServer(this.server);
  }

  /** Down for [downMs] at least. What [work] writes is there before a client can connect again. */
  async restart<T>(downMs: number, work: () => Promise<T>) {
    this.proxy.refuse(true);
    try {
      await this.stopServing();
      const down = sleep(downMs);
      await this.serve();
      const done = await work();
      await down;
      return { ...done, backAtMs: Date.now() };
    } finally {
      this.proxy.refuse(false);
    }
  }

  pairing() {
    const out = runCli(this.baseDir, [
      "auth",
      "pairing",
      "create",
      "--base-url",
      `http://127.0.0.1:${this.port}`,
      "--ttl",
      "30m",
      "--label",
      "perf-harness",
    ]);
    const url = /Pair URL:\s*(\S+)/.exec(out)?.[1];
    if (!url) throw new Error(`no pairing url: ${out}`);
    return url;
  }

  sequence() {
    return Number(
      (
        this.db.prepare("SELECT MAX(sequence) AS n FROM orchestration_events").get() as {
          n: number;
        }
      ).n,
    );
  }

  messages(threadId: string, count = 1_000): HostMessage[] {
    const rows = (
      this.db
        .prepare(
          `SELECT message.message_id AS id, message.role, message.run_id AS runId, run.status AS runStatus, json_extract(message.payload_json, '$.text') AS text
           FROM orchestration_v2_projection_messages message LEFT JOIN orchestration_v2_projection_runs run ON run.run_id = message.run_id
           WHERE message.thread_id = ? ORDER BY run.ordinal IS NULL DESC, run.ordinal DESC, message.created_at DESC, message.rowid DESC LIMIT ?`,
        )
        .all(threadId, count) as Array<{
        id: string;
        role: string;
        runId: string | null;
        runStatus: string | null;
        text: string;
      }>
    ).toReversed();
    const lastReply = new Map(
      rows.flatMap((row) => (row.role === "assistant" ? [[row.runId, row.id]] : [])),
    );
    return rows.map((row) => ({
      id: row.id,
      length: row.text.length,
      digest: markName(row.text),
      stands:
        row.role === "user" ||
        (row.runStatus === "completed" && lastReply.get(row.runId) === row.id),
    }));
  }

  threads() {
    return this.db
      .prepare(
        "SELECT thread_id AS id, title, updated_at AS updatedAt FROM orchestration_v2_projection_threads WHERE deleted_at IS NULL AND archived_at IS NULL ORDER BY updated_at DESC",
      )
      .all() as Array<{ id: string; title: string; updatedAt: string }>;
  }

  messageEvents(threadId: string, after: number) {
    const rows = this.db
      .prepare(
        "SELECT sequence, occurred_at AS at, json_extract(payload_json, '$.id') AS id, json_extract(payload_json, '$.text') AS text FROM orchestration_events WHERE stream_id = ? AND sequence > ? AND event_type = 'message.updated' ORDER BY sequence",
      )
      .all(threadId, after) as Array<{ sequence: number; at: string; id: string; text: string }>;
    return rows.map(({ text, ...event }) => ({ ...event, digest: markName(text) }));
  }

  openRuns(threadId: string) {
    return Number(
      (
        this.db
          .prepare(
            "SELECT COUNT(*) AS n FROM orchestration_v2_projection_runs WHERE thread_id = ? AND status NOT IN ('completed', 'failed', 'interrupted', 'cancelled')",
          )
          .get(threadId) as { n: number }
      ).n,
    );
  }

  async rename(threadId: string, title: string) {
    await this.dispatch.dispatch({
      type: "thread.metadata.update",
      commandId: CommandId.make(crypto.randomUUID()),
      threadId: ThreadId.make(threadId),
      title,
    });
  }

  async settled(threadIds: ReadonlyArray<string>, timeoutMs = 120_000) {
    const deadline = Date.now() + timeoutMs;
    for (const id of threadIds)
      while (this.openRuns(id) > 0) {
        if (Date.now() > deadline) throw new Error(`${id} is still running`);
        await sleep(50);
      }
  }

  async close() {
    await this.proxy.close();
    this.reader?.close();
    await this.stopServing();
    NodeFS.rmSync(this.baseDir, { recursive: true, force: true });
  }
}

const EVENTS_PER_STEP = 8;

/** Runs until `/quit`, a signal, or with [run] until the process that started it lets go of its input. */
async function serve(
  baseDir: string,
  port: number,
  slowPort: number,
  controlPort: number,
  run: string,
) {
  const hosts: Host[] = [];
  let quitting: Promise<unknown> | null = null;
  const quit = () => (quitting ??= Promise.allSettled(hosts.map((host) => host.close())));
  const quitAndExit = (code: number) => void quit().then(() => process.exit(code));
  for (const signal of ["SIGINT", "SIGTERM", "SIGHUP"] as const)
    process.on(signal, () => quitAndExit(130));
  if (run) process.stdin.on("close", () => quitAndExit(0)).resume();
  try {
    await answer(hosts, quit, baseDir, port, slowPort, controlPort, run);
  } catch (error) {
    await quit();
    throw error;
  }
}

async function answer(
  hosts: Host[],
  quit: () => Promise<unknown>,
  baseDir: string,
  port: number,
  slowPort: number,
  controlPort: number,
  run: string,
) {
  for (const wanted of [port, slowPort, controlPort]) {
    if (LIVE_PORTS.includes(wanted))
      throw new Error(`port ${wanted} belongs to the live T3 Code app`);
    await assertPortFree(wanted);
  }
  const slowDir = `${baseDir}-slow`;
  const main = await Host.start(hosts, templateOf(baseDir), baseDir, port);
  const slow = await Host.start(hosts, templateOf(baseDir), slowDir, slowPort, crypto.randomUUID());
  const fixture = fixtureOf(baseDir)!;
  let sent = 0;
  const say = async (threadId: string, marker = "") => {
    sent += 1;
    await main.dispatch.send(threadId, `Request ${sent}. ${userText(9_000 + sent)}${marker}`);
  };
  /** What an agent left behind while the phone was away: `events` in all, spread over `threads` threads. */
  const work = async (events: number, threads: number) => {
    const from = main.sequence();
    const others = main
      .threads()
      .map((thread) => thread.id)
      .filter((id) => id.startsWith("seed-"))
      .slice(0, Math.max(0, threads - 1));
    const steps = Math.max(1, Math.round((events - others.length * 20) / EVENTS_PER_STEP));
    await say(LARGE_THREADS.agent, ` [[eval:steps:${steps}:4000:0]]`);
    await main.settled([LARGE_THREADS.agent]);
    for (const id of others) await say(id);
    await main.settled(others);
    const renamed = others.at(-1) ?? LARGE_THREADS.agent;
    const title = `Changed ${sent}`;
    await main.rename(renamed, title);
    return {
      events: main.sequence() - from,
      threads: others.length + 1,
      changed: [LARGE_THREADS.agent, ...others],
      renamed: { id: renamed, title },
    };
  };
  const hostNamed = (name: string | null) => (name === "slow" ? slow : main);

  type Answer = (query: URLSearchParams) => unknown;
  const endpoints: Record<string, Answer> = {
    "GET /info": () => ({
      run,
      fixture,
      threads: LARGE_THREADS,
      main: { port, environmentId: main.dispatch.environmentId },
      slow: { port: slowPort, environmentId: slow.dispatch.environmentId },
    }),
    "GET /connections": (query) => ({ answered: hostNamed(query.get("host")).proxy.answered() }),
    "GET /thread": (query) => {
      const id = query.get("id")!;
      return {
        sequence: main.sequence(),
        running: main.openRuns(id) > 0,
        messages: main.messages(id),
      };
    },
    "GET /threads": () => ({ sequence: main.sequence(), threads: main.threads() }),
    "GET /message-events": (query) =>
      main.messageEvents(query.get("id")!, Number(query.get("after") ?? "0")),
    "GET /ws-events": (query) => ({
      seq: main.proxy.seq(),
      events: main.proxy.events(Number(query.get("since") ?? "0")),
    }),
    "POST /pairing": (query) => ({ url: hostNamed(query.get("host")).pairing() }),
    "POST /work": (query) =>
      work(Number(query.get("events") ?? "52"), Number(query.get("threads") ?? "1")),
    "POST /agent": async (query) => {
      const sequence = main.sequence();
      await say(
        query.get("id") ?? LARGE_THREADS.agent,
        ` [[eval:steps:${query.get("steps") ?? "40"}:4000:${query.get("gap") ?? "1000"}]]`,
      );
      return { sequence };
    },
    "POST /stream": async (query) => {
      await say(
        LARGE_THREADS.opened,
        ` [[eval:md:${query.get("bytes") ?? "20000"}:${query.get("ms") ?? "25"}:${query.get("chunk") ?? "24"}]]`,
      );
      return { sequence: main.sequence() };
    },
    "POST /settled": async (query) => {
      await main.settled([query.get("id")!]);
      return { sequence: main.sequence() };
    },
    "POST /restart": (query) =>
      main.restart(Number(query.get("down") ?? "8000"), () =>
        work(Number(query.get("events") ?? "20"), 1),
      ),
    "POST /network": (query) => {
      const { proxy } = hostNamed(query.get("host"));
      if (query.has("rtt"))
        proxy.shape(Number(query.get("rtt")), Number(query.get("handshakes") ?? "1"));
      if (query.has("silence")) proxy.silenceOpenConnections();
      return { ok: true };
    },
  };
  const control = NodeHttp.createServer(async (request, response) => {
    const url = new URL(request.url ?? "/", "http://127.0.0.1");
    const reply = (status: number, body: unknown) => {
      response.writeHead(status, { "content-type": "application/json" });
      response.end(JSON.stringify(body));
    };
    try {
      if (url.pathname === "/quit") {
        await quit();
        reply(200, { ok: true });
        process.exit(0);
      }
      const answer = endpoints[`${request.method} ${url.pathname}`];
      if (!answer) return reply(404, { error: "not found" });
      reply(200, await answer(url.searchParams));
    } catch (error) {
      reply(500, { error: String(error) });
    }
  });
  control.listen(controlPort, "127.0.0.1", () =>
    log(`large host ready, control on ${controlPort}`),
  );
}

if (import.meta.main) {
  const baseDir = NodePath.resolve(arg("base-dir"));
  const command = process.argv[2];
  const run = async () => {
    if (command === "create") {
      await create(baseDir, Number(arg("scale", "1")));
    } else if (command === "run") {
      await serve(
        baseDir,
        Number(arg("port", "47731")),
        Number(arg("slow-port", "47733")),
        Number(arg("control-port", "47732")),
        arg("run", ""),
      );
    } else if (command === "remove") {
      for (const directory of [baseDir, `${baseDir}-slow`, templateOf(baseDir)])
        NodeFS.rmSync(directory, { recursive: true, force: true });
    } else throw new Error("say create, run or remove");
  };
  run().catch((error) => {
    console.error(error);
    process.exit(1);
  });
}
