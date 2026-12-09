// Builds realistic OrchestrationV2ThreadProjection values (decoded/Type side) for the cache benchmarks.
import {
  EnvironmentId,
  ThreadId,
  type OrchestrationV2ThreadProjection,
} from "@t3tools/contracts";
import * as DateTime from "effect/DateTime";
import { v2Projection } from "../../packages/client-runtime/src/state/orchestrationV2TestFixtures.ts";
import { commandOutput, FILE_PATHS, markdownReply, pickFrom, rng, unifiedDiff } from "./content.ts";

export const environmentId = EnvironmentId.make("environment-perf");
export const threadId = ThreadId.make("thread-perf-0001");

const base = DateTime.makeUnsafe("2026-11-20T09:00:00.000Z");
const at = (s: number) => DateTime.add(base, { seconds: s });

/** Builds a thread whose visibleTurnItems has exactly `rows` rows (~20 rows per turn). */
export function buildProjection(rows: number, seed = 42, scale = 1): OrchestrationV2ThreadProjection {
  const r = rng(seed + rows);
  const turnItems: any[] = [];
  const messages: any[] = [];
  const runs: any[] = [];
  let ordinal = 0;
  let turn = 0;
  let t = 0;
  const common = (id: string, runId: string | null, title: string | null) => ({
    id,
    threadId,
    runId,
    nodeId: null,
    providerThreadId: runId ? "pthread-perf" : null,
    providerTurnId: runId ? `pturn-${turn}` : null,
    nativeItemRef: null,
    parentItemId: null,
    ordinal: ordinal++,
    status: "completed",
    title,
    startedAt: at(t),
    completedAt: at(t + 2),
    updatedAt: at(t + 2),
  });
  while (turnItems.length < rows) {
    turn++;
    const runId = `run-${turn}`;
    const userMessageId = `msg-user-${turn}`;
    const userText = markdownReply(r, 80 + Math.floor(r() * 400));
    t += 30;
    runs.push({
      id: runId,
      threadId,
      ordinal: turn,
      providerInstanceId: "codex",
      modelSelection: { instanceId: "codex", model: "gpt-5.4" },
      providerThreadId: "pthread-perf",
      userMessageId,
      rootNodeId: null,
      activeAttemptId: null,
      status: "completed",
      requestedAt: at(t),
      startedAt: at(t + 1),
      completedAt: at(t + 120),
      checkpointId: null,
      contextHandoffId: null,
    });
    messages.push({
      createdBy: "user",
      creationSource: "mobile",
      id: userMessageId,
      threadId,
      runId,
      nodeId: null,
      role: "user",
      text: userText,
      attachments: [],
      streaming: false,
      createdAt: at(t),
      updatedAt: at(t),
    });
    turnItems.push({
      ...common(`item-${turn}-user`, null, null),
      type: "user_message",
      createdBy: "user",
      creationSource: "mobile",
      messageId: userMessageId,
      inputIntent: "turn_start",
      text: userText,
      attachments: [],
    });
    const work = 14 + Math.floor(r() * 8);
    for (let w = 0; w < work && turnItems.length < rows - 1; w++) {
      t += 3;
      const roll = r();
      const id = `item-${turn}-w${w}`;
      if (roll < 0.15) {
        turnItems.push({ ...common(id, runId, null), type: "reasoning", text: markdownReply(r, 150 + Math.floor(r() * 600)), streaming: false });
      } else if (roll < 0.6) {
        const failed = r() < 0.08;
        turnItems.push({
          ...common(id, runId, null),
          type: "command_execution",
          input: pickFrom(r, [
            "rg -n \"decodeStoredThreadSnapshot\" packages apps",
            "pnpm --filter @t3tools/client-runtime test",
            "git status --short",
            "sed -n '1,200p' packages/client-runtime/src/platform/threadCacheEncoding.ts",
            "pnpm typecheck",
          ]),
          output: commandOutput(r, Math.floor((200 + Math.floor(r() * 1800)) * scale)),
          exitCode: failed ? 1 : 0,
          outputIndicatesFailure: failed,
        });
      } else if (roll < 0.78) {
        const file = pickFrom(r, FILE_PATHS);
        turnItems.push({
          ...common(id, runId, `Edited ${file}`),
          type: "file_change",
          fileName: file,
          additions: Math.floor(r() * 60),
          deletions: Math.floor(r() * 30),
          diffStr: unifiedDiff(r, file),
        });
      } else if (roll < 0.9) {
        turnItems.push({
          ...common(id, runId, null),
          type: "file_search",
          pattern: "decodeStoredThreadSnapshot",
          results: Array.from({ length: 1 + Math.floor(r() * 6) }, () => ({
            fileName: pickFrom(r, FILE_PATHS),
            line: 1 + Math.floor(r() * 500),
            preview: "  const stored = yield* decodeCompatible(raw);",
          })),
        });
      } else if (roll < 0.95) {
        turnItems.push({
          ...common(id, runId, null),
          type: "web_search",
          patterns: ["hermes bytecode JSON.parse performance"],
          results: Array.from({ length: 3 }, (_, i) => ({
            title: `Result ${i} about Hermes performance`,
            url: `https://example.com/hermes/${turn}/${i}`,
            snippet: "Hermes compiles JavaScript ahead of time to bytecode and starts quickly.",
          })),
        });
      } else {
        turnItems.push({
          ...common(id, runId, null),
          type: "todo_list",
          planId: `plan-${turn}`,
          steps: [
            { id: "1", text: "Read the cache decoder", status: "completed" },
            { id: "2", text: "Measure decode in Hermes", status: "completed" },
            { id: "3", text: "Write up the numbers", status: "running" },
          ],
        });
      }
    }
    if (turnItems.length < rows) {
      t += 5;
      const assistantMessageId = `msg-assistant-${turn}`;
      const text = markdownReply(r, Math.floor((500 + Math.floor(r() * 3500)) * scale));
      messages.push({
        id: assistantMessageId,
        threadId,
        runId,
        nodeId: null,
        role: "assistant",
        text,
        attachments: [],
        streaming: false,
        createdAt: at(t),
        updatedAt: at(t),
        createdBy: "agent",
        creationSource: "web",
      });
      turnItems.push({
        ...common(`item-${turn}-assistant`, runId, null),
        type: "assistant_message",
        messageId: assistantMessageId,
        text,
        streaming: false,
      });
    }
  }
  const visibleTurnItems = turnItems.map((item, position) => ({
    position,
    visibility: "local",
    sourceThreadId: threadId,
    sourceItemId: item.id,
    item,
  }));
  return {
    ...v2Projection,
    thread: { ...v2Projection.thread, id: threadId },
    runs,
    messages,
    turnItems,
    visibleTurnItems,
  } as unknown as OrchestrationV2ThreadProjection;
}

export const storedThread = (projection: OrchestrationV2ThreadProjection) => ({
  environmentId,
  threadId,
  snapshot: { snapshotSequence: 1234, projection, historyCursor: null, hasMoreHistory: false },
});
