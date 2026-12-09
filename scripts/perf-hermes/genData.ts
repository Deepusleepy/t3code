// Node-side: encode realistic threads with the app's REAL compact encoder and write data modules
// (`globalThis.__PERF_DATA = {...}`) that are prepended to the benchmark bundles.
import * as Effect from "effect/Effect";
import * as Option from "effect/Option";
import * as Schema from "effect/Schema";
import { OrchestrationV2ProjectedTurnItemJson } from "@t3tools/contracts";
import {
  decodeStoredThreadSnapshot,
  makeStoredThreadSnapshotEncoder,
} from "../../packages/client-runtime/src/platform/threadCacheEncoding.ts";
import { buildProjection, storedThread } from "./genThread.ts";
import { markdownReply, rng } from "./content.ts";
import * as fs from "node:fs";

const outDir = process.argv[2]!;
fs.mkdirSync(outDir, { recursive: true });
const encodeRow = Schema.encodeSync(OrchestrationV2ProjectedTurnItemJson);
const WINDOW = 80;

for (const [label, rows, scale] of [["50", 50, 1], ["400", 400, 1], ["3000", 3000, 1], ["3000lean", 3000, 0.4]] as const) {
  const projection = buildProjection(rows, 42, scale);
  const encode = makeStoredThreadSnapshotEncoder({
    format: "compact",
    yieldToHost: Effect.void,
    maxJsonLength: Number.MAX_SAFE_INTEGER,
  });
  const full = Option.getOrThrow(Effect.runSync(encode(storedThread(projection))));
  // Bounded window: same snapshot shape, only the last 80 visible rows and the runs/messages they use.
  const lastRows = projection.visibleTurnItems.slice(-WINDOW);
  const runIds = new Set(lastRows.map((row) => row.item.runId));
  const windowProjection = {
    ...projection,
    turnItems: lastRows.map((row) => row.item),
    visibleTurnItems: lastRows.map((row, position) => ({ ...row, position })),
    runs: projection.runs.filter((run) => runIds.has(run.id)),
    messages: projection.messages.filter((m) => runIds.has(m.runId)),
  } as typeof projection;
  const encodeW = makeStoredThreadSnapshotEncoder({
    format: "compact",
    yieldToHost: Effect.void,
    maxJsonLength: Number.MAX_SAFE_INTEGER,
  });
  const windowed = Option.getOrThrow(Effect.runSync(encodeW(storedThread(windowProjection))));
  // Per-row store: each visible row is its own JSON record (as a row-per-item SQLite table would hold).
  const rowRecords = lastRows.map((row) => JSON.stringify(encodeRow(row)));
  // Sanity: the real decoder accepts what we wrote.
  const decoded = Effect.runSync(decodeStoredThreadSnapshot(full));
  if (decoded.snapshot.projection.visibleTurnItems.length !== rows) throw new Error("bad decode");
  Effect.runSync(decodeStoredThreadSnapshot(windowed));
  const fitsCache = full.length <= 4 * 1024 * 1024;
  const meta = {
    label,
    rows,
    fullJsonChars: full.length,
    windowJsonChars: windowed.length,
    rowRecordsChars: rowRecords.reduce((a, s) => a + s.length, 0),
    messages: projection.messages.length,
    runs: projection.runs.length,
    fitsAppCacheLimit4MiB: fitsCache,
  };
  console.log(JSON.stringify(meta));
  fs.writeFileSync(
    `${outDir}/thread-${label}.data.js`,
    `globalThis.__PERF_DATA = ${JSON.stringify({ meta, full, windowed, rowRecords })};\n`,
  );
}

// Streaming markdown reply (~20 KB) for the markdown benchmark.
const reply = markdownReply(rng(7), 20_000);
fs.writeFileSync(`${outDir}/markdown.data.js`, `globalThis.__PERF_MD = ${JSON.stringify(reply)};\n`);
fs.writeFileSync(`${outDir}/markdown-sample.md`, reply);
console.log(JSON.stringify({ markdownChars: reply.length }));
