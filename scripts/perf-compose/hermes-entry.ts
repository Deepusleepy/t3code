// Headless-Hermes spike entry (apps/perf-compose): the real Effect Schema decoders from
// @t3tools/contracts that client-runtime's RPC client runs on every shell and thread stream
// chunk, exposed as plain global functions that take the raw socket frame text.
import { OrchestrationV2ShellStreamItem, OrchestrationV2ThreadStreamItem } from "@t3tools/contracts";
import * as Schema from "effect/Schema";

declare const __nowMs: undefined | (() => number);
const now = typeof __nowMs === "function" ? __nowMs : () => Date.now();

let decodeShellItem: ((u: unknown) => unknown) | undefined;
let decodeThreadItem: ((u: unknown) => unknown) | undefined;

function decoders() {
  decodeShellItem ??= Schema.decodeUnknownSync(Schema.toCodecJson(OrchestrationV2ShellStreamItem));
  decodeThreadItem ??= Schema.decodeUnknownSync(Schema.toCodecJson(OrchestrationV2ThreadStreamItem));
}

function decodeFrame(text: string, decode: (u: unknown) => unknown) {
  const t0 = now();
  const frame = JSON.parse(text) as { values?: unknown[] } | Array<{ values?: unknown[] }>;
  const messages = Array.isArray(frame) ? frame : [frame];
  const t1 = now();
  let threads = 0;
  let rows = 0;
  let snapshots = 0;
  for (const message of messages) {
    for (const value of message.values ?? []) {
      const item = decode(value) as {
        kind: string;
        snapshot?: { threads: unknown[] };
        projection?: { visibleTurnItems: unknown[] };
      };
      if (item.kind === "snapshot") snapshots++;
      if (item.kind === "snapshot" && item.snapshot) threads += item.snapshot.threads.length;
      if (item.kind === "snapshot" && item.projection) rows += item.projection.visibleTurnItems.length;
    }
  }
  const t2 = now();
  return JSON.stringify({ parseMs: t1 - t0, decodeMs: t2 - t1, snapshots, threads, rows, bytes: text.length });
}

const g = globalThis as Record<string, unknown>;
g.__t3init = () => {
  const t0 = now();
  decoders();
  return JSON.stringify({ decoderBuildMs: now() - t0 });
};
g.__t3decodeShellFrame = (text: string) => {
  decoders();
  return decodeFrame(text, decodeShellItem!);
};
g.__t3decodeThreadFrame = (text: string) => {
  decoders();
  return decodeFrame(text, decodeThreadItem!);
};
