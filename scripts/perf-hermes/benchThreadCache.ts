// Thread cache decode, with the app's real decoder. globalThis.__PERF_DATA and __PERF_OP are
// prepended by run.sh. One op per process so "cold" is a true first call.
import * as Effect from "effect/Effect";
import * as Schema from "effect/Schema";
import { OrchestrationV2ProjectedTurnItemJson } from "@t3tools/contracts";
import { decodeStoredThreadSnapshot } from "../../packages/client-runtime/src/platform/threadCacheEncoding.ts";
import { bench, now, out } from "./harness.ts";

const g = globalThis as any;
const data = g.__PERF_DATA as {
  meta: { label: string; rows: number; fullJsonChars: number };
  full: string;
  windowed: string;
  rowRecords: string[];
};
const op: string = g.__PERF_OP;
const decodeRow = Schema.decodeUnknownSync(OrchestrationV2ProjectedTurnItemJson);

const ops: Record<string, () => unknown> = {
  // What the app does now: one JSON string -> Schema.fromJsonString(Union(compact, full)) + checks.
  decodeFull: () => Effect.runSync(decodeStoredThreadSnapshot(data.full)),
  // Same decoder, but the stored record holds only the last 80 rows (bounded window record).
  decodeWindow80: () => Effect.runSync(decodeStoredThreadSnapshot(data.windowed)),
  // Per-row store: parse + schema-decode only the last 80 row records.
  perRowLast80: () => data.rowRecords.map((s) => decodeRow(JSON.parse(s))),
  // Per-row store with no schema walk at all.
  perRowLast80ParseOnly: () => data.rowRecords.map((s) => JSON.parse(s)),
  // Whole blob, JSON.parse only (no schema walk).
  jsonParseFull: () => JSON.parse(data.full),
};
const t0 = now();
const fn = ops[op];
if (!fn) throw new Error("unknown op " + op);
bench(`threadCache.${op}.${data.meta.label}`, fn, {
  warmup: 3,
  iters: data.meta.rows >= 3000 && op === "decodeFull" ? 20 : 25,
  extra: { rows: data.meta.rows, fullJsonChars: data.meta.fullJsonChars },
});
out("TOTAL_SCRIPT_MS " + (now() - t0));
