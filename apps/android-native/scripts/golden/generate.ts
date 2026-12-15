import { mkdirSync, readFileSync, rmSync, writeFileSync } from "node:fs";
import { dirname, join } from "node:path";
import * as Exit from "effect/Exit";
import * as Schema from "effect/Schema";
import * as SchemaAST from "effect/SchemaAST";
import * as auth from "./src/auth.ts";
import * as environment from "./src/environment.ts";
import * as v from "./src/orchestrationV2.ts";
import { WsRpcGroup } from "./src/rpc.ts";
import { applyThreadHistoryPage, applyThreadStreamItem, initialThreadStreamState } from "../client-runtime/src/state/threadStream.ts";
import { omitLocalVisibleTurnItems } from "../shared/src/orchestrationV2BoundedSnapshot.ts";
import { dedupeHistoryPageBodies, dedupeSnapshotBodies, dedupeSubagentBodies, dedupeTurnItemBodies } from "../shared/src/orchestrationV2DedupedBodies.ts";

const out = process.env.OUT!;
const seedsDir = process.env.SEEDS!;
rmSync(out, { recursive: true, force: true });
mkdirSync(out, { recursive: true });

type ManifestEntry = { name: string; method: string | null; direction: "client" | "server" | "http" | "value"; expect: string };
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

// The server marks a decoded value to ask for a compact form; decoding a marked seed would read it as already compact.
function encodeMarked(schema: Schema.Top, seed: unknown, markers: object): any {
  const codec = Schema.toCodecJson(schema);
  const decode = Schema.decodeUnknownSync(codec as any);
  const wire = Schema.encodeSync(codec as any)({ ...(decode(seed) as object), ...markers });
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

// Dialects: one window through every lossless encoding the server offers
const clone = <T>(value: T): T => JSON.parse(JSON.stringify(value));
const eventSeeds = new Map((lines("appendix-A.jsonl") as any[]).map((seed) => [seed.event.type as string, seed.event.payload]));
const itemSeeds = new Map((lines("appendix-B.jsonl") as any[]).map((seed) => [seed.event.payload.type as string, seed.event.payload]));
const record = (type: string, patch: object) => ({ ...clone(eventSeeds.get(type)), ...patch });
const turnItem = (type: string, patch: object) => ({ ...clone(itemSeeds.get(type)), ...patch });
const at = (minute: number) => `2026-12-15T09:${String(minute).padStart(2, "0")}:00.000Z`;
const answer = "The list now keeps its scroll position.\n\n```kotlin\nstate.scrollToItem(index)\n```";
const files = [
  { path: "app/Feed.kt", kind: "modified", additions: 12, deletions: 3 },
  { path: "app/Scroll.kt", kind: "added", additions: 40, deletions: 0 },
];
const windowRecords = {
  runs: [
    record("run.created", { id: "r1", ordinal: 1, userMessageId: "m1", status: "completed", startedAt: at(1), completedAt: at(9) }),
    record("run.created", { id: "r2", ordinal: 2, userMessageId: "m3", status: "running", requestedAt: at(10), startedAt: at(10) }),
  ],
  attempts: [record("run-attempt.created", { id: "a1", runId: "r1", rootNodeId: "n1", status: "completed" })],
  subagents: [record("subagent.updated", { id: "sa1", runId: "r1", title: "Audit scroll state", prompt: "Read Feed.kt and list every scroll write.", result: "Three writes, one racing the layout pass.", status: "completed", childThreadId: "t9" })],
  runtimeRequests: [record("runtime-request.updated", { id: "rq1" })],
  messages: [
    record("message.updated", { id: "m1", runId: "r1", text: "Fix the scroll jank in the feed" }),
    record("message.updated", { id: "m2", runId: "r1", role: "assistant", createdBy: "agent", creationSource: "provider", text: answer }),
    record("message.updated", { id: "m3", runId: "r2", text: "Now add a test" }),
  ],
  plans: [record("plan.updated", { id: "plan1", runId: "r1", markdown: "## Plan\n1. Measure" })],
  checkpoints: [record("checkpoint.captured", { id: "cp1", runId: "r1", files })],
};
const links: Record<string, object> = {
  user_message: { messageId: "m1", text: "Fix the scroll jank in the feed" },
  assistant_message: { messageId: "m2", text: answer },
  proposed_plan: { planId: "plan1", markdown: "## Plan\n1. Measure" },
  checkpoint: { checkpointId: "cp1", files },
  subagent: { subagentId: "sa1", childThreadId: "t9", prompt: "Read Feed.kt and list every scroll write.", result: "Three writes, one racing the layout pass." },
  approval_request: { requestId: "rq1" },
};
const windowItems = [...itemSeeds.keys()].map((type, index) => turnItem(type, { id: "i-" + type, ordinal: index + 3, ...links[type] }));
const retained = turnItem("user_input_request", { id: "i-retained", ordinal: 2, status: "completed" });
const inheritedItem = turnItem("assistant_message", { id: "i-parent", threadId: "t0", runId: "r0", messageId: "m0", text: "Earlier, in the parent thread." });
const row = (item: any, visibility: string, position: number) => ({ position, visibility, sourceThreadId: item.threadId, sourceItemId: item.id, item });
const emptySnapshot = s6[5];
const windowProjection = {
  ...clone(emptySnapshot.projection),
  ...windowRecords,
  turnItems: [...windowItems, retained],
  visibleTurnItems: [row(inheritedItem, "inherited", 0), ...windowItems.map((item, index) => row(item, "local", index + 1))],
  updatedAt: at(12),
};
const windowSnapshot = { kind: "snapshot", snapshotSequence: 90, projection: windowProjection, historyCursor: "cursor-1", hasMoreHistory: true, latestLocalTurnOrdinal: 29 };
const dedupedProjection = dedupeSnapshotBodies(windowProjection as any) as any;
const dialects: Record<string, object> = {
  plain: windowSnapshot,
  ids: windowSnapshot,
  "turn-items": { ...windowSnapshot, projection: omitLocalVisibleTurnItems(windowProjection as any), turnItemsOmitLocalVisible: true },
  deduped: { ...windowSnapshot, projection: dedupedProjection },
  all: { ...windowSnapshot, projection: omitLocalVisibleTurnItems(dedupedProjection), turnItemsOmitLocalVisible: true },
};
const withIds = (name: string) => (name === "ids" || name === "all" ? { idTable: true } : {});
for (const [name, value] of Object.entries(dialects)) {
  write("dialect/thread-" + name, encodeMarked(threadOut, value, withIds(name)), { method: M.subscribeThread, direction: "value", expect: "same window as dialect/thread-plain" });
}

const olderItems = [
  turnItem("user_message", { id: "i-old-user", runId: "r0", ordinal: 1, messageId: "m-old", text: "Where is the feed built?" }),
  turnItem("subagent", { id: "i-old-agent", runId: "r0", ordinal: 2, subagentId: "sa-old", prompt: "Find the feed builder.", result: "It is in FeedDeriver." }),
  turnItem("command_execution", { id: "i-old-command", runId: "r0", ordinal: 2 }),
];
const historyPage = {
  snapshotSequence: 90,
  items: [row(inheritedItem, "inherited", 0), ...olderItems.map((item, index) => row(item, "local", index + 1))],
  nextCursor: null,
  hasMoreHistory: false,
  subagents: [record("subagent.updated", { id: "sa-old", prompt: "Find the feed builder.", result: "It is in FeedDeriver.", status: "completed" })],
  messages: [record("message.updated", { id: "m-old", runId: "r0", text: "Where is the feed built?" })],
};
const historyDialects: Record<string, object> = {
  plain: historyPage,
  ids: historyPage,
  deduped: dedupeHistoryPageBodies(historyPage as any),
  all: dedupeHistoryPageBodies(historyPage as any),
};
for (const [name, value] of Object.entries(historyDialects)) {
  write("dialect/history-" + name, encodeMarked(v.OrchestrationV2ThreadHistoryPage, value, withIds(name)), { method: "GET history", direction: "http", expect: "same page as dialect/history-plain" });
}

const olderSettled = { before: "2026-12-01T00:00:00.000Z", asOfSequence: 50, counts: [{ projectId: "p1", count: 3 }, { projectId: "p2", count: 1 }] };
// A current server always sends the run times, null when there is none; older ones left them out.
const listedThread = { ...baseThread, latestRunRequestedAt: null, latestRunStartedAt: null, latestRunCompletedAt: null };
const shellSnapshot = {
  kind: "snapshot",
  snapshot: {
    schemaVersion: 2,
    snapshotSequence: 50,
    projects: [baseProject, { ...baseProject, id: "p2", title: "Site", workspaceRoot: "/work/site", defaultModelSelection: baseThread.modelSelection }],
    threads: [
      { ...listedThread, id: "t1", title: "Running", status: "running", latestRunId: "r1", activeRunId: "r1", latestRunRequestedAt: "2026-12-15T08:04:00.000Z", latestRunStartedAt: "2026-12-15T08:04:01.000Z", updatedAt: "2026-12-15T08:05:00.000Z", branch: "feature/scroll", worktreePath: "/work/app-scroll", itemCount: 14, visibleItemCount: 14 },
      { ...listedThread, id: "t2", projectId: "p2", title: "Waiting", lineage: { parentThreadId: "t1", relationshipToParent: "fork", rootThreadId: "t1" }, pendingRuntimeRequest: { id: "rq1", kind: "command", createdAt: "2026-12-15T08:00:00.000Z", blocking: true }, status: "waiting", branch: "feature/scroll", providerInstanceHistory: ["codex", "claude"] },
      { ...listedThread, id: "t3", title: "Settled", group: null, settledOverride: "settled", settledAt: "2026-12-14T08:00:00.000Z", updatedAt: "2026-12-14T08:00:00.000Z", createdAt: "2026-12-14T08:00:00.000Z", lineage: { ...baseThread.lineage, rootThreadId: "t3" }, creationSource: "web", runtimeMode: "full-access" },
    ],
    archivedThreads: [],
    olderSettled,
  },
};
const shellForms: Record<string, object> = { plain: {}, compact: { compactShell: true }, ids: { idTable: true }, all: { compactShell: true, idTable: true } };
for (const [name, markers] of Object.entries(shellForms)) {
  write("dialect/shell-" + name, encodeMarked(shellOut, shellSnapshot, markers), { method: M.subscribeShell, direction: "value", expect: "same shell as dialect/shell-plain" });
}
const shellThreadUpdate = { kind: "thread.updated", sequence: 51, location: "active", thread: shellSnapshot.snapshot.threads[2] };
const shellProjectUpdate = { kind: "project.updated", sequence: 52, project: baseProject };
write("dialect/shell-thread-updated-plain", encode(shellOut, shellThreadUpdate), { method: M.subscribeShell, direction: "value", expect: "thread row" });
write("dialect/shell-thread-updated-compact", encodeMarked(shellOut, shellThreadUpdate, { compactShell: true }), { method: M.subscribeShell, direction: "value", expect: "same thread row" });
write("dialect/shell-project-updated-plain", encode(shellOut, shellProjectUpdate), { method: M.subscribeShell, direction: "value", expect: "project row" });
write("dialect/shell-project-updated-compact", encodeMarked(shellOut, shellProjectUpdate, { compactShell: true }), { method: M.subscribeShell, direction: "value", expect: "same project row" });

// Traces: the reference client's own reducer says what each script must end as
const threadCodec = Schema.toCodecJson(threadOut) as any;
const decodeThreadItem = Schema.decodeUnknownSync(threadCodec);
const encodeThreadItem = Schema.encodeSync(threadCodec);
const pageCodec = Schema.toCodecJson(v.OrchestrationV2ThreadHistoryPage) as any;
type Step = { value: any } | { history: { cursor: string; page: any } };
const event = (type: string, payload: object, extra: object = {}) => ({ kind: "event", sequence: 0, event: { id: "e", threadId: "t1", occurredAt: at(20), type, payload, ...extra } });
const itemEvent = (type: string, patch: object) => event("turn-item.updated", turnItem(type, patch));
function trace(name: string, snapshot: any, script: Array<any>, expect: string) {
  let sequence = snapshot.snapshotSequence;
  let state = applyThreadStreamItem(initialThreadStreamState, decodeThreadItem(clone(snapshot)));
  const steps: Step[] = [];
  for (const entry of script) {
    if (entry.history) {
      state = applyThreadHistoryPage(state, entry.history.cursor, Schema.decodeUnknownSync(pageCodec)(clone(entry.history.page)) as any);
      steps.push(entry);
      continue;
    }
    const value = entry.raw ?? encode(threadOut, entry.kind === "synchronized" ? entry : { ...entry, sequence: (sequence += 1), ...(entry.event ? { event: { ...entry.event, id: "e" + sequence } } : {}) });
    if (entry.raw) sequence = entry.raw.sequence;
    state = applyThreadStreamItem(state, decodeThreadItem(clone(value)));
    steps.push({ value });
  }
  const expected = encodeThreadItem({
    kind: "snapshot",
    snapshotSequence: state.sequence,
    projection: state.projection,
    historyCursor: state.historyCursor,
    hasMoreHistory: state.historyCursor !== null,
    latestLocalTurnOrdinal: state.partial?.latestLocalTurnOrdinal ?? null,
  } as any);
  write("trace/" + name, { snapshot, steps, expected, partial: state.partial !== null }, { method: M.subscribeThread, direction: "value", expect });
}

const everyEvent = (lines("appendix-A.jsonl") as any[]).map((seed) => seed);
const everyItem = [...itemSeeds.keys()].map((type, index) => itemEvent(type, { id: "i-" + type, ordinal: index + 1 }));
trace("lifecycle", encode(threadOut, emptySnapshot), [...everyEvent, ...everyItem, ...s6.slice(7, 13)], "every event and item type, then a streamed reply");

const held = (source: any): any => ({
  messageText: (id: string) => source.messages.find((message: any) => message.id === id)?.text,
  checkpointFiles: (id: string) => source.checkpoints.find((checkpoint: any) => checkpoint.id === id)?.files,
  subagent: (id: string) => source.subagents.find((subagent: any) => subagent.id === id),
});
const reply = record("message.updated", { id: "m4", runId: "r2", role: "assistant", createdBy: "agent", creationSource: "provider", text: "Added FeedScrollTest.", streaming: false });
const longReasoning = "Reading the scroll handler to see which write wins.\nThe layout pass runs after the first write, so the second write lands on a stale index.";
const freshAgent = record("subagent.updated", { id: "sa2", runId: "r2", title: "Write the test", prompt: "Write FeedScrollTest.", result: null, status: "running" });
const doneAgent = { ...freshAgent, result: "FeedScrollTest passes.", status: "completed" };
const windowScript = [
  itemEvent("command_execution", { id: "i-unloaded", runId: "r0", ordinal: 1 }),
  itemEvent("command_execution", { id: "i-new-command", runId: "r2", ordinal: 30, status: "running", completedAt: null }),
  event("message.updated", reply),
  event("turn-item.updated", dedupeTurnItemBodies(turnItem("assistant_message", { id: "i-reply", runId: "r2", ordinal: 31, messageId: "m4", text: reply.text }) as any, held({ ...windowRecords, messages: [reply] }))),
  event("subagent.updated", freshAgent),
  event("subagent.updated", dedupeSubagentBodies(doneAgent as any, freshAgent as any)),
  event("turn-item.updated", dedupeTurnItemBodies(turnItem("subagent", { id: "i-agent", runId: "r2", ordinal: 32, subagentId: "sa2", prompt: doneAgent.prompt, result: doneAgent.result }) as any, held({ ...windowRecords, subagents: [doneAgent] }))),
  event("checkpoint.captured", record("checkpoint.captured", { id: "cp2", runId: "r2", files })),
  event("turn-item.updated", dedupeTurnItemBodies(turnItem("checkpoint", { id: "i-checkpoint-2", runId: "r2", ordinal: 33, checkpointId: "cp2", files }) as any, held({ ...windowRecords, checkpoints: [{ id: "cp2", files }] }))),
  itemEvent("reasoning", { id: "i-thinking", runId: "r2", ordinal: 34, status: "running", completedAt: null, text: "", streaming: true }),
  { kind: "text-delta", target: "turn-item", id: "i-thinking", offset: 0, chunk: longReasoning, occurredAt: at(21) },
  itemEvent("reasoning", { id: "i-thinking", runId: "r2", ordinal: 34, text: "Reading the scroll handler to see which write wins.…", textOmitted: true }),
  event("run.created", record("run.created", { id: "r3", ordinal: 3, userMessageId: "m5", status: "queued", requestedAt: at(22) })),
  itemEvent("user_message", { id: "i-queued", runId: "r3", ordinal: 35, messageId: "m5", inputIntent: "queued_turn", text: "Then update the docs" }),
  event("run.updated", record("run.created", { id: "r2", ordinal: 2, userMessageId: "m3", status: "completed", requestedAt: at(10), startedAt: at(10), completedAt: at(23) })),
  event("run.updated", record("run.created", { id: "r3", ordinal: 3, userMessageId: "m5", status: "running", requestedAt: at(22), startedAt: at(23) })),
  itemEvent("run_interrupt_request", { id: "i-stop", runId: "r3", ordinal: 36 }),
  event("run-attempt.updated", record("run-attempt.created", { id: "a3", runId: "r3", rootNodeId: "n1", status: "superseded" })),
  itemEvent("run_interrupt_result", { id: "i-stopped", runId: "r3", ordinal: 37 }),
  itemEvent("run_interrupt_request", { id: "i-stop", runId: "r3", ordinal: 36, status: "cancelled" }),
  event("thread.visit-recorded", { lastVisitedAt: at(24) }),
  event("provider-thread.updated", record("provider-thread.updated", { id: "pt1", appThreadId: "t1", status: "active" })),
  { raw: { kind: "event", sequence: 190, event: { id: "e190", threadId: "t1", occurredAt: at(25), type: "future.thing", payload: { anything: [1, { nested: true }] } } } },
  event("run.created", record("run.created", { id: "r4", ordinal: 4, userMessageId: "m6", status: "running", requestedAt: at(26), startedAt: at(26) })),
  itemEvent("file_change", { id: "i-undone", runId: "r4", ordinal: 38 }),
  event("run.updated", record("run.created", { id: "r4", ordinal: 4, userMessageId: "m6", status: "rolled_back", requestedAt: at(26), startedAt: at(26), completedAt: at(27) })),
  itemEvent("command_execution", { id: "i-late-loaded", runId: "r1", ordinal: 4 }),
  { history: { cursor: "stale-cursor", page: historyPage } },
  { history: { cursor: "cursor-1", page: encodeMarked(v.OrchestrationV2ThreadHistoryPage, dedupeHistoryPageBodies(historyPage as any), { idTable: true }) } },
];
trace("window-live", encodeMarked(threadOut, dialects.all, { idTable: true }), windowScript.filter((entry: any) => !entry.history), "bounded window with live updates, still partial");
trace("window", encodeMarked(threadOut, dialects.all, { idTable: true }), windowScript, "bounded window through every compact form, live updates, then an older page");

// Contract: the field names each decoder table has to account for
// A compact-form wrapper encodes to unchecked JSON, so its wire shape is the codec under its last encoding link.
const documentOf = (schema: Schema.Top): any => {
  const ast = schema.ast as any;
  const wrapped = ast.encoding?.at(-1)?.to._tag === "Declaration";
  const inner = wrapped ? Schema.make(SchemaAST.replaceEncoding(ast, ast.encoding.length > 1 ? ast.encoding.slice(0, -1) : undefined)) : Schema.toCodecJson(schema);
  return Schema.toJsonSchemaDocument(inner as any);
};
function variants(document: any, node: any): any[] {
  if (node === undefined || node === null) return [];
  if (node.$ref) return variants(document, document.definitions[node.$ref.split("/").pop()]);
  const nested = node.anyOf ?? node.oneOf ?? node.allOf;
  return nested ? nested.flatMap((inner: any) => variants(document, inner)) : [node];
}
function shapes(schema: Schema.Top, path: string, where?: [string, string]): any[] {
  const document = documentOf(schema);
  let nodes = variants(document, document.schema);
  for (const step of path === "" ? [] : path.split(".")) {
    nodes = nodes.flatMap((node) => variants(document, step === "[]" ? node.items : node.properties?.[step]));
  }
  return where ? nodes.filter((node) => node.properties?.[where[0]]?.enum?.includes(where[1])) : nodes;
}
const fieldsOf = (nodes: any[], wireOnly: Record<string, string> = {}) =>
  [...new Set(nodes.flatMap((node) => Object.keys(node.properties ?? {})).map((name) => wireOnly[name] ?? name))].sort();
const valuesOf = (nodes: any[], field: string) => [...new Set(nodes.flatMap((node) => node.properties?.[field]?.enum ?? []))].sort();
const idTable = { idTable: "ids" };
const projection = (path: string) => shapes(v.OrchestrationV2ThreadProjection, path);
const shell = (path: string) => shapes(v.OrchestrationV2ShellSnapshot, path);
const contract: Record<string, string[]> = {
  threadItem: fieldsOf(shapes(v.OrchestrationV2ThreadStreamItem, ""), idTable),
  threadItemKinds: valuesOf(shapes(v.OrchestrationV2ThreadStreamItem, ""), "kind"),
  historyPage: fieldsOf(shapes(v.OrchestrationV2ThreadHistoryPage, ""), idTable),
  projection: fieldsOf(projection("")),
  thread: fieldsOf(projection("thread")),
  modelSelection: fieldsOf(projection("thread.modelSelection")),
  lineage: fieldsOf(projection("thread.lineage")),
  run: fieldsOf(projection("runs.[]")),
  attempt: fieldsOf(projection("attempts.[]")),
  message: fieldsOf(projection("messages.[]")),
  attachment: fieldsOf(projection("messages.[].attachments.[]")),
  request: fieldsOf(projection("runtimeRequests.[]")),
  capability: fieldsOf(projection("runtimeRequests.[].responseCapability")),
  subagent: fieldsOf(projection("subagents.[]")),
  plan: fieldsOf(projection("plans.[]")),
  checkpoint: fieldsOf(projection("checkpoints.[]")),
  checkpointFile: fieldsOf(projection("checkpoints.[].files.[]")),
  fileTotals: fieldsOf(projection("checkpoints.[].filesTotal")),
  providerThread: fieldsOf(projection("providerThreads.[]")),
  row: fieldsOf(projection("visibleTurnItems.[]")),
  item: fieldsOf(projection("turnItems.[]")),
  itemTypes: valuesOf(projection("turnItems.[]"), "type"),
  itemDeferredWork: fieldsOf(projection("turnItems.[].deferredWork")),
  itemModelSwitch: fieldsOf(projection("turnItems.[].modelSwitch")),
  itemSteps: fieldsOf(projection("turnItems.[].steps.[]")),
  itemQuestions: fieldsOf(projection("turnItems.[].questions.[]")),
  itemQuestionOptions: fieldsOf(projection("turnItems.[].questions.[].options.[]")),
  itemOptions: fieldsOf(projection("turnItems.[].options.[]")),
  itemChanges: fieldsOf(projection("turnItems.[].changes.[]")),
  itemFailure: fieldsOf(projection("turnItems.[].failure")),
  itemPreview: fieldsOf(projection("turnItems.[].preview")),
  itemSource: fieldsOf(projection("turnItems.[].source")),
  event: fieldsOf(shapes(v.OrchestrationV2StoredEvent, "event")),
  eventTypes: valuesOf(shapes(v.OrchestrationV2StoredEvent, "event"), "type"),
  visit: fieldsOf(shapes(v.OrchestrationV2StoredEvent, "event", ["type", "thread.visit-recorded"]).flatMap((node) => [node.properties.payload])),
  shellItem: fieldsOf(shapes(v.OrchestrationV2ShellStreamItemBase, ""), idTable),
  shellItemKinds: valuesOf(shapes(v.OrchestrationV2ShellStreamItemBase, ""), "kind"),
  shellSnapshot: fieldsOf(shell("")),
  olderSettled: fieldsOf(shell("olderSettled")),
  settledCount: fieldsOf(shell("olderSettled.counts.[]")),
  shellThread: fieldsOf(shell("threads.[]")),
  pendingRequest: fieldsOf(shell("threads.[].pendingRuntimeRequest")),
  visibleMessage: fieldsOf(shell("threads.[].latestVisibleMessage")),
  backgroundTask: fieldsOf(shell("threads.[].pendingBackgroundTasks.[]")),
  group: fieldsOf(shell("threads.[].group")),
  project: fieldsOf(shell("projects.[]")),
  runStatuses: valuesOf([...projection("runs.[]"), ...shell("threads.[]")], "status"),
  itemStatuses: valuesOf(projection("turnItems.[]"), "status"),
  requestStatuses: valuesOf(projection("runtimeRequests.[]"), "status"),
  messageRoles: valuesOf(projection("messages.[]"), "role"),
  capabilityTypes: valuesOf(projection("runtimeRequests.[].responseCapability"), "type"),
  rowVisibilities: valuesOf(projection("visibleTurnItems.[]"), "visibility"),
  deltaTargets: valuesOf(shapes(v.OrchestrationV2ThreadStreamItem, ""), "target"),
  shellLocations: valuesOf(shapes(v.OrchestrationV2ShellStreamItemBase, ""), "location"),
};
for (const [name, fields] of Object.entries(contract)) if (fields.length === 0) throw Error("contract shape " + name + " resolved to nothing");
write("contract/fields", contract, { method: null, direction: "value", expect: "field names per decoder table" });

writeFileSync(join(out, "manifest.json"), JSON.stringify({ pin: "6f0bb52a577378040423710ce49b3ff32d26a387", fixtures: manifest }, null, 2) + "\n");
console.log(manifest.length + " fixtures");
