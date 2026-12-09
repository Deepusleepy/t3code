// Headless client-runtime boot: evaluate the connection/state modules the mobile app imports,
// then decode one stored shell snapshot (the home list cache). run.sh sets globalThis.__T0 right
// before this bundle starts, so module evaluation is timed from the first module init.
import * as connection from "@t3tools/client-runtime/connection";
import * as platform from "@t3tools/client-runtime/platform";
import * as shell from "@t3tools/client-runtime/state/shell";
import * as threads from "@t3tools/client-runtime/state/threads";
import * as runtime from "@t3tools/client-runtime/state/runtime";
import * as connections from "@t3tools/client-runtime/state/connections";
import * as queryPersistence from "@t3tools/client-runtime/state/query-persistence";
import * as rpc from "@t3tools/client-runtime/rpc";
import * as relay from "@t3tools/client-runtime/relay";
import * as errors from "@t3tools/client-runtime/errors";
import * as authorization from "@t3tools/client-runtime/authorization";
import * as projection from "@t3tools/client-runtime/state/orchestration-v2-projection";
import * as threadStream from "@t3tools/client-runtime/state/thread-stream";
import * as orchestration from "@t3tools/client-runtime/state/orchestration";
import * as Effect from "effect/Effect";
import { now, out } from "./harness.ts";

const g = globalThis as any;
const tEval = now();
g.__keep = [connection, platform, shell, threads, runtime, connections, queryPersistence, rpc, relay, errors, authorization, projection, threadStream, orchestration];
const evalMs = tEval - g.__T0;
const raw: string = g.__PERF_SHELL;
const t1 = now();
const decoded = Effect.runSync(shell.decodeStoredShellSnapshot(raw)) as any;
const firstDecodeMs = now() - t1;
const samples: number[] = [];
for (let i = 0; i < 25; i++) {
  const t = now();
  Effect.runSync(shell.decodeStoredShellSnapshot(raw));
  samples.push(now() - t);
}
samples.sort((a, b) => a - b);
out(
  "BOOT " +
    JSON.stringify({
      moduleEvalMs: evalMs,
      firstShellDecodeMs: firstDecodeMs,
      bootTotalMs: evalMs + firstDecodeMs,
      warmShellDecodeMedianMs: (samples[12]! + samples[12]!) / 2,
      warmShellDecodeP90Ms: samples[Math.ceil(0.9 * 25) - 1],
      warmShellDecodeMinMs: samples[0],
      warmShellDecodeMaxMs: samples[24],
      threads: decoded.snapshot.threads.length,
      shellJsonChars: raw.length,
    }),
);
