// oxlint-disable effecttsgo/global-timers, effecttsgo/global-console -- a tiny stdio ACP agent spawned by the server; plain Node keeps it dependency-free.
/**
 * Scripted stand-in for the `fx` CLI used by the Android benchmark's seeded server. A prompt
 * without a marker gets `assistantText` of the prompt's hash, so every app sees the same thread.
 * What each `[[eval:...]]` marker does is in README.md.
 */
import * as NodeReadline from "node:readline";

import {
  assistantText,
  longMarkdown,
  RICH_REPLIES,
  toolOutput,
  userText,
  type RichReply,
} from "./fixtures.ts";

const MODEL = "eval/scripted";

type Json = null | boolean | number | string | Json[] | { [key: string]: Json };
interface Message {
  readonly id?: number | string;
  readonly method?: string;
  readonly params?: { [key: string]: Json };
}

const send = (message: object) => process.stdout.write(`${JSON.stringify(message)}\n`);
const sleep = (ms: number) => new Promise<void>((resolve) => setTimeout(resolve, ms));
const update = (sessionId: string, value: object) =>
  send({ jsonrpc: "2.0", method: "session/update", params: { sessionId, update: value } });

const select = (id: string, category: string, currentValue: string, values: string[]) => ({
  id,
  name: id,
  category,
  type: "select",
  currentValue,
  options: values.map((value) => ({ value, name: value })),
});
const configOptions = [
  select("model", "model", MODEL, [MODEL]),
  select("mode", "mode", "full-access", ["auto", "ask", "full-access"]),
  select("effort", "thought_level", "auto", ["auto", "low", "medium", "high"]),
];
const modes = {
  currentModeId: "full-access",
  availableModes: ["auto", "ask", "full-access"].map((id) => ({ id, name: id })),
};

const cancelled = new Set<string>();
let sessionCount = 0;

export function promptSeed(prompt: string): number {
  let hash = 7;
  for (let index = 0; index < prompt.length; index++)
    hash = (hash * 31 + prompt.charCodeAt(index)) >>> 0;
  return hash % 100_000;
}

function reply(sessionId: string, messageId: string, text: string) {
  update(sessionId, {
    sessionUpdate: "agent_message_chunk",
    messageId,
    content: { type: "text", text },
  });
}

function toolCalls(sessionId: string, turn: number) {
  const calls = [
    {
      kind: "read",
      title: "Read src/thread/loadThread.ts",
      rawInput: { path: "src/thread/loadThread.ts" },
      output: "export async function loadThread(id: string) {\n  return cache.read(id);\n}\n",
    },
    {
      kind: "search",
      title: "Search for cache.write",
      rawInput: { pattern: "cache.write" },
      output: "src/thread/loadThread.ts:5\nsrc/thread/cache.ts:12\n",
    },
    {
      kind: "execute",
      title: "Run vp test run src/thread",
      rawInput: { command: "vp test run src/thread" },
      output: " ✓ src/thread/loadThread.test.ts (6 tests) 41ms\n\n Test Files  1 passed (1)\n",
    },
    {
      kind: "edit",
      title: "Edit src/thread/loadThread.ts",
      rawInput: { path: "src/thread/loadThread.ts" },
      output: "Applied 1 edit.",
    },
  ];
  calls.forEach((call, index) => {
    const toolCallId = `${sessionId}-tool-${turn}-${index}`;
    update(sessionId, {
      sessionUpdate: "tool_call",
      toolCallId,
      title: call.title,
      kind: call.kind,
      status: "in_progress",
      rawInput: call.rawInput,
    });
    update(sessionId, {
      sessionUpdate: "tool_call_update",
      toolCallId,
      status: "completed",
      content: [{ type: "content", content: { type: "text", text: call.output } }],
    });
  });
}

const STEP_KINDS = [
  { kind: "execute", title: (n: number) => `Run vp test run src/module${n % 97}` },
  { kind: "read", title: (n: number) => `Read src/module${n % 97}/index.ts` },
  { kind: "execute", title: (n: number) => `Run rg -n "cache" src/module${n % 97}` },
  { kind: "edit", title: (n: number) => `Edit src/module${n % 97}/index.ts` },
] as const;

function workStep(sessionId: string, id: string, seed: number, step: number, bytes: number) {
  reply(sessionId, id, `Step ${step}. ${userText(seed)}`);
  const { kind, title } = STEP_KINDS[step % STEP_KINDS.length]!;
  const path = `src/module${seed % 97}/index.ts`;
  const call = { toolCallId: `${id}-tool`, title: title(seed), kind };
  update(sessionId, {
    sessionUpdate: "tool_call",
    ...call,
    status: "in_progress",
    rawInput: kind === "execute" ? { command: title(seed).slice(4) } : { path },
  });
  update(sessionId, {
    sessionUpdate: "tool_call_update",
    toolCallId: call.toolCallId,
    status: "completed",
    content:
      kind === "edit"
        ? [
            {
              type: "diff",
              path,
              oldText: toolOutput(seed, bytes / 4),
              newText: toolOutput(seed + 1, bytes / 4),
            },
          ]
        : [{ type: "content", content: { type: "text", text: toolOutput(seed, bytes) } }],
  });
}

async function runPrompt(sessionId: string, prompt: string, turn: number): Promise<object> {
  const messageId = `${sessionId}-m${turn}`;
  const sentinel = /\[\[eval:sentinel:([^\]]+)\]\]/.exec(prompt);
  if (sentinel) {
    reply(sessionId, messageId, `Acknowledged ${sentinel[1]}. The cached thread is now current.`);
    return { stopReason: "end_turn" };
  }
  const md = /\[\[eval:md:(\d+):(\d+):(\d+)\]\]/.exec(prompt);
  if (md) {
    const text = longMarkdown(Number(md[1]));
    const chunkMs = Number(md[2]);
    const size = Math.max(1, Number(md[3]));
    for (let index = 0; index < text.length; index += size) {
      if (cancelled.has(sessionId)) return { stopReason: "cancelled" };
      reply(sessionId, messageId, text.slice(index, index + size));
      if (chunkMs > 0) await sleep(chunkMs);
    }
    return { stopReason: "end_turn" };
  }
  const rich = /\[\[eval:rich:([\w-]+)\]\]/.exec(prompt);
  if (rich) {
    reply(sessionId, messageId, RICH_REPLIES[rich[1] as RichReply]());
    return { stopReason: "end_turn" };
  }
  const steps = /\[\[eval:steps:(\d+):(\d+):(\d+)\]\]/.exec(prompt);
  if (steps) {
    const [count, bytes, gapMs] = steps.slice(1).map(Number) as [number, number, number];
    const seed = promptSeed(prompt);
    for (let step = 1; step <= count; step++) {
      if (cancelled.has(sessionId)) return { stopReason: "cancelled" };
      workStep(sessionId, `${messageId}-${step}`, seed + step, step, bytes);
      if (gapMs > 0) await sleep(gapMs);
    }
    reply(sessionId, `${messageId}-end`, assistantText(seed));
    return { stopReason: "end_turn" };
  }
  if (prompt.includes("[[eval:work]]")) {
    toolCalls(sessionId, turn);
    reply(sessionId, messageId, longMarkdown(1_200));
    return { stopReason: "end_turn" };
  }
  reply(sessionId, messageId, assistantText(promptSeed(prompt)));
  return { stopReason: "end_turn" };
}

const turns = new Map<string, number>();

async function handle(message: Message) {
  if (message.method === undefined) return;
  const respond = (result: object) => send({ jsonrpc: "2.0", id: message.id, result });
  const params = message.params ?? {};
  const sessionId = typeof params.sessionId === "string" ? params.sessionId : "";
  switch (message.method) {
    case "initialize":
      return respond({
        protocolVersion: 1,
        agentCapabilities: {
          loadSession: true,
          promptCapabilities: { image: true, audio: false, embeddedContext: true },
          mcpCapabilities: { http: true, sse: true, acp: true },
          sessionCapabilities: { list: {}, resume: {}, close: {}, systemPrompt: {} },
        },
        agentInfo: { name: "fx", title: "fx", version: "0.0.14" },
        authMethods: [],
      });
    case "session/new": {
      sessionCount += 1;
      return respond({
        sessionId: `perf-session-${process.pid}-${String(sessionCount).padStart(4, "0")}`,
        configOptions,
        modes,
      });
    }
    case "session/load":
    case "session/resume":
      return respond({ configOptions, modes });
    case "session/set_config_option":
      return respond({ configOptions });
    case "session/cancel":
      cancelled.add(sessionId);
      return;
    case "session/prompt": {
      cancelled.delete(sessionId);
      const turn = (turns.get(sessionId) ?? 0) + 1;
      turns.set(sessionId, turn);
      const blocks = Array.isArray(params.prompt) ? params.prompt : [];
      const text = blocks
        .map((block) =>
          block && typeof block === "object" && !Array.isArray(block) ? block.text : "",
        )
        .filter((value) => typeof value === "string")
        .join("\n");
      return respond(await runPrompt(sessionId, text, turn));
    }
    default:
      if (message.id !== undefined) return respond({});
  }
}

function main(args: ReadonlyArray<string>) {
  const probes: Record<string, string> = {
    "--version": "fx 0.0.14",
    status: JSON.stringify({ auth: "eval", model: MODEL }),
    models: JSON.stringify({ ids: [MODEL] }),
  };
  const probe = probes[args[0] ?? ""];
  if (probe !== undefined) return console.log(probe);
  if (args[0] !== "acp") {
    console.error(`fake-fx: unsupported command ${args.join(" ")}`);
    process.exitCode = 2;
    return;
  }
  NodeReadline.createInterface({ input: process.stdin }).on("line", (line) => {
    if (line.trim()) void handle(JSON.parse(line) as Message);
  });
}

if (import.meta.main) main(process.argv.slice(2));
