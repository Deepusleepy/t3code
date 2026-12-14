import { mkdirSync, readFileSync, rmSync, writeFileSync } from "node:fs";
import { dirname, join } from "node:path";
import * as Exit from "effect/Exit";
import * as Schema from "effect/Schema";
import * as auth from "./src/auth.ts";
import * as environment from "./src/environment.ts";
import * as v from "./src/orchestrationV2.ts";
import { WsRpcGroup } from "./src/rpc.ts";

const out = process.env.OUT!;
const seedsDir = process.env.SEEDS!;
rmSync(out, { recursive: true, force: true });
mkdirSync(out, { recursive: true });

type ManifestEntry = { name: string; method: string | null; direction: "client" | "server" | "http"; expect: string };
const manifest: ManifestEntry[] = [];

function lines(file: string): unknown[] {
  return readFileSync(join(seedsDir, file), "utf8")
    .split("\n")
    .filter((line) => line.startsWith("{") || line.startsWith("["))
    .map((line) => JSON.parse(line));
}

function write(name: string, value: unknown, entry: Omit<ManifestEntry, "name">) {
  if (manifest.some((existing) => existing.name === name)) throw Error("duplicate fixture " + name);
  manifest.push({ name, ...entry });
  const path = join(out, name + ".json");
  mkdirSync(dirname(path), { recursive: true });
  writeFileSync(path, JSON.stringify(value, null, 2) + "\n");
}

function encode(schema: Schema.Top, seed: unknown): any {
  const codec = Schema.toCodecJson(schema);
  const decode = Schema.decodeUnknownSync(codec as any);
  const wire = Schema.encodeSync(codec as any)(decode(seed));
  decode(JSON.parse(JSON.stringify(wire)));
  return wire;
}

function rpc(tag: string) {
  const found = WsRpcGroup.requests.get(tag);
  if (!found) throw Error("unknown rpc " + tag);
  return found as any;
}

let nextId = 100;
function request(tag: string, payload: unknown) {
  return { _tag: "Request", id: String(nextId++), tag, payload: encode(rpc(tag).payloadSchema, payload), headers: [] };
}

const M = v.ORCHESTRATION_V2_WS_METHODS;
const shellOut = v.OrchestrationV2RpcSchemas.subscribeShell.output;
const threadOut = v.OrchestrationV2RpcSchemas.subscribeThread.output;
const chunk = (requestId: string, schema: Schema.Top, values: unknown[]) => ({
  _tag: "Chunk",
  requestId,
  values: values.map((value) => encode(schema, value)),
});
const exitCodec = (success: Schema.Top, error: Schema.Top) =>
  Schema.toCodecJson(Schema.Exit(success, error, Schema.Defect()));

// Discovery and auth
const s2 = lines("section-2.jsonl") as any[];
const descriptor = s2[0];
write("auth/descriptor", encode(environment.ExecutionEnvironmentDescriptor, descriptor), { method: "GET /.well-known/t3/environment", direction: "http", expect: "protocol 2" });
const legacy = { ...descriptor };
delete legacy.orchestrationProtocolVersion;
delete legacy.capabilities;
write("auth/descriptor-legacy", encode(environment.ExecutionEnvironmentDescriptor, { ...legacy, capabilities: {} }), { method: "GET /.well-known/t3/environment", direction: "http", expect: "protocol missing => 1" });
write("auth/token-dpop", encode(auth.AuthAccessTokenResult, s2[1]), { method: "POST /oauth/token", direction: "http", expect: "DPoP 3600s" });
write("auth/token-bearer", encode(auth.AuthAccessTokenResult, s2[2]), { method: "POST /oauth/token", direction: "http", expect: "Bearer 2592000s" });
const exchange = encode(auth.AuthTokenExchangeRequest, {
  grant_type: "urn:ietf:params:oauth:grant-type:token-exchange",
  subject_token: "PAIR",
  subject_token_type: "urn:t3:params:oauth:token-type:environment-bootstrap",
  requested_token_type: "urn:ietf:params:oauth:token-type:access_token",
  client_label: "Android",
  client_device_type: "mobile",
  client_os: "android",
});
write("auth/token-exchange-form", { form: new URLSearchParams(exchange).toString() }, { method: "POST /oauth/token", direction: "client", expect: "form body" });
write("auth/websocket-ticket", encode(auth.AuthWebSocketTicketResult, s2[7]), { method: "POST /api/auth/websocket-ticket/rpc", direction: "http", expect: "ticket" });
write("auth/session", encode(auth.AuthSessionState, s2[8]), { method: "GET /api/auth/session", direction: "http", expect: "authenticated" });
for (const [index, name] of [[9, "error-invalid-request"], [10, "error-auth-invalid"], [11, "error-scope-required"], [12, "error-protocol-incompatible"]] as const) {
  write("auth/" + name, s2[index], { method: null, direction: "http", expect: "error body" });
}

// Framing
const s3 = lines("section-3.jsonl") as any[];
const framing = ["request-shell", "chunk-snapshot-and-marker", "ack", "interrupt", "exit-interrupt", "request-probe", "exit-success-value", "exit-success-null", "exit-fail-typed", "exit-die", "defect", "ping", "pong", "eof", "envelope-array"];
const CLIENT_TAGS = new Set(["Request", "Ack", "Interrupt", "Ping", "Eof"]);
const frameDirection = (frame: unknown): "client" | "server" => {
  const first = (Array.isArray(frame) ? frame[0] : frame) as { _tag?: string };
  return CLIENT_TAGS.has(first._tag ?? "") ? "client" : "server";
};
s3.forEach((frame, index) => write("framing/" + framing[index], frame, { method: null, direction: frameDirection(frame), expect: framing[index]! }));
const dispatchExit = exitCodec(v.OrchestrationV2DispatchCommandResult, v.OrchestrationV2DispatchCommandError);
write("framing/exit-typed-encoded", {
  _tag: "Exit",
  requestId: "4",
  exit: Schema.encodeSync(dispatchExit as any)(
    Exit.fail(Schema.decodeUnknownSync(v.OrchestrationV2DispatchCommandError as any)({ _tag: "OrchestrationV2DispatchCommandError", commandId: "c1", commandType: "message.dispatch", message: "Command rejected" })),
  ),
}, { method: M.dispatchCommand, direction: "server", expect: "typed failure" });
write("framing/stream-end", { _tag: "Exit", requestId: "20", exit: Schema.encodeSync(Schema.toCodecJson(Schema.Exit(Schema.Void, Schema.String, Schema.Defect())) as any)(Exit.void) }, { method: M.subscribeThread, direction: "server", expect: "void success" });
const tricky = "quote \" backslash \\ tab \t newline \n emoji 😀 cjk 漢字 nul-ish \u0001";
write("framing/chunk-escaped-text", chunk("20", threadOut, [
  { kind: "text-delta", sequence: 60, target: "message", id: "m9", offset: 0, chunk: tricky, occurredAt: "2026-12-15T08:00:00.000Z" },
  { kind: "text-delta", sequence: 61, target: "message", id: "m9", offset: tricky.length, chunk: "😀", occurredAt: "2026-12-15T08:00:00.000Z" },
]), { method: M.subscribeThread, direction: "server", expect: "escapes and surrogate pairs" });

// Shell
const s5 = lines("section-5.jsonl") as any[];
write("shell/request-cold", request(M.subscribeShell, { requestCompletionMarker: true }), { method: M.subscribeShell, direction: "client", expect: "cold" });
write("shell/request-resume", request(M.subscribeShell, { afterSequence: 40, requestCompletionMarker: true }), { method: M.subscribeShell, direction: "client", expect: "resume" });
const shellNames = ["snapshot", "synchronized", "refresh-only", "project-updated", "thread-updated", "thread-patched", "cursor", "thread-removed", "project-removed", "synchronized-through", "snapshot-required"];
s5.slice(2, 13).forEach((value, index) => write("shell/" + shellNames[index], chunk("10", shellOut, [value]), { method: M.subscribeShell, direction: "server", expect: shellNames[index]! }));
const baseThread = s5[2].snapshot.threads[0];
const baseProject = s5[2].snapshot.projects[0];
write("shell/empty-baseline", chunk("10", shellOut, [{ kind: "snapshot", snapshot: { schemaVersion: 2, snapshotSequence: 7, threads: [], archivedThreads: [], projects: [] } }, { kind: "synchronized" }]), { method: M.subscribeShell, direction: "server", expect: "empty membership" });
write("shell/two-projects-same-titles", chunk("10", shellOut, [{
  kind: "snapshot",
  snapshot: {
    schemaVersion: 2,
    snapshotSequence: 50,
    projects: [baseProject, { ...baseProject, id: "p2", title: "Site", workspaceRoot: "/work/site" }],
    threads: [
      { ...baseThread, id: "t1", title: "Same title", status: "running", latestRunId: "r1", activeRunId: "r1", updatedAt: "2026-12-15T08:05:00.000Z" },
      { ...baseThread, id: "t2", projectId: "p2", title: "Same title", lineage: { ...baseThread.lineage, rootThreadId: "t2" }, pendingRuntimeRequest: { id: "rq1", kind: "command", createdAt: "2026-12-15T08:00:00.000Z", blocking: true }, status: "waiting" },
      { ...baseThread, id: "t3", title: "Settled", group: null, settledOverride: "settled", settledAt: "2026-12-14T08:00:00.000Z", lineage: { ...baseThread.lineage, rootThreadId: "t3" } },
    ],
    archivedThreads: [{ ...baseThread, id: "t4", title: "Archived", group: null, archivedAt: "2026-12-14T08:00:00.000Z", lineage: { ...baseThread.lineage, rootThreadId: "t4" } }],
  },
}, { kind: "synchronized" }]), { method: M.subscribeShell, direction: "server", expect: "4 threads 2 projects" });
write("shell/thread-archived-move", chunk("10", shellOut, [{ kind: "thread.updated", sequence: 51, location: "archive", thread: { ...baseThread, archivedAt: "2026-12-15T09:00:00.000Z" } }]), { method: M.subscribeShell, direction: "server", expect: "archive location removes from list" });

// Detail
const s6 = lines("section-6.jsonl") as any[];
write("detail/request-bounded", request(M.subscribeThread, { threadId: "t1", requestCompletionMarker: true, acceptBoundedSnapshot: true, acceptPrunedOffWindowMessages: true, acceptTextDeltas: true }), { method: M.subscribeThread, direction: "client", expect: "bounded" });
write("detail/request-resume", request(M.subscribeThread, { threadId: "t1", afterSequence: 40, requestCompletionMarker: true, acceptBoundedSnapshot: true, acceptPrunedOffWindowMessages: true, acceptTextDeltas: true }), { method: M.subscribeThread, direction: "client", expect: "resume" });
write("detail/snapshot-bounded", chunk("20", threadOut, [s6[4]]), { method: M.subscribeThread, direction: "server", expect: "bounded with cursor" });
write("detail/snapshot-full-empty", chunk("20", threadOut, [s6[5]]), { method: M.subscribeThread, direction: "server", expect: "empty full" });
write("detail/history-page", encode(v.OrchestrationV2ThreadHistoryPage, s6[6]), { method: "GET history", direction: "http", expect: "one item terminal page" });
write("detail/history-page-more", encode(v.OrchestrationV2ThreadHistoryPage, { ...s6[6], nextCursor: "eyJ2IjoxfQ", hasMoreHistory: true }), { method: "GET history", direction: "http", expect: "more" });
write("detail/trace-stream", { chunks: [chunk("20", threadOut, [s6[5]]), chunk("20", threadOut, s6.slice(7, 10)), chunk("20", threadOut, s6.slice(10, 12)), chunk("20", threadOut, s6.slice(12, 14))] }, { method: M.subscribeThread, direction: "server", expect: "Hi😀 then ! then done, run completed" });
write("detail/delta-variants", chunk("20", threadOut, s6.slice(14, 18)), { method: M.subscribeThread, direction: "server", expect: "turn-item, plan, message without mirror" });

// Events: every domain event and every turn item variant
for (const [letter, schema] of [["A", v.OrchestrationV2DomainEvent], ["B", v.OrchestrationV2TurnItem]] as const) {
  const union = (Schema.toJsonSchemaDocument(Schema.toCodecJson(schema)) as any).schema;
  const expected = new Set<string>(union.anyOf.flatMap((variant: any) => variant.properties.type.enum));
  for (const seed of lines("appendix-" + letter + ".jsonl") as any[]) {
    const type = letter === "A" ? seed.event.type : seed.event.payload.type;
    if (!expected.delete(type)) throw Error("Duplicate or unknown " + type);
    const frame = chunk("20", threadOut, [seed]);
    if (frame.values[0].kind !== "event") throw Error("Event dropped " + type);
    write("events/" + letter + "-" + type, frame, { method: M.subscribeThread, direction: "server", expect: type });
  }
  if (expected.size) throw Error("Missing " + [...expected].join(", "));
}

// Commands
const s7 = lines("section-7.jsonl") as any[];
const commandRequests = s7.filter((line) => line._tag === "Request");
for (const line of commandRequests) {
  const encoded = request(line.tag, line.payload);
  const name = line.tag === M.launchThread ? "launch" : line.payload.type + "-" + line.payload.commandId;
  write("commands/" + name, encoded, { method: line.tag, direction: "client", expect: line.payload.type ?? "launch" });
}
write("commands/dispatch-result", { _tag: "Exit", requestId: "35", exit: Schema.encodeSync(dispatchExit as any)(Exit.succeed(Schema.decodeUnknownSync(v.OrchestrationV2DispatchCommandResult as any)({ sequence: 48 }))) }, { method: M.dispatchCommand, direction: "server", expect: "sequence 48" });
write("commands/dispatch-auth-failure", s7.find((line) => line.exit?._tag === "Failure"), { method: M.dispatchCommand, direction: "server", expect: "auth failure" });
const sendBase = commandRequests.find((line) => line.payload.type === "message.dispatch").payload;
s7.filter((line) => line.dispatchMode !== undefined).forEach((mode, index) => {
  write("commands/send-mode-" + index, request(M.dispatchCommand, { ...sendBase, commandId: "cm" + index, messageId: "mm" + index, ...mode }), { method: M.dispatchCommand, direction: "client", expect: mode.dispatchMode.type });
});

writeFileSync(join(out, "manifest.json"), JSON.stringify({ pin: "6f0bb52a577378040423710ce49b3ff32d26a387", fixtures: manifest }, null, 2) + "\n");
console.log(manifest.length + " fixtures");
