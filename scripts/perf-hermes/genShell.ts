// Node-side: a stored shell snapshot (home list cache) with many threads, encoded by the app's real encoder.
import * as Effect from "effect/Effect";
import * as DateTime from "effect/DateTime";
import { EnvironmentId, ProjectId, ThreadId } from "@t3tools/contracts";
import { makeStoredShellSnapshotEncoder } from "../../packages/client-runtime/src/platform/shellCacheEncoding.ts";
import { decodeStoredShellSnapshot } from "../../packages/client-runtime/src/state/shell.ts";
import { ORCHESTRATION_CACHE_SCHEMA_VERSION } from "../../packages/client-runtime/src/platform/orchestrationCache.ts";
import { v2Project, v2ThreadShell } from "../../packages/client-runtime/src/state/orchestrationV2TestFixtures.ts";
import * as fs from "node:fs";

const outDir = process.argv[2]!;
const THREADS = Number(process.argv[3] ?? 200);
const PROJECTS = 12;
const base = DateTime.makeUnsafe("2026-11-20T09:00:00.000Z");
const projects = Array.from({ length: PROJECTS }, (_, i) => ({
  ...v2Project,
  id: ProjectId.make(`project-${i}`),
  title: `Project ${i}`,
  workspaceRoot: `/home/dev/src/project-${i}`,
}));
const threads = Array.from({ length: THREADS }, (_, i) => ({
  ...v2ThreadShell,
  id: ThreadId.make(`thread-${i}`),
  projectId: projects[i % PROJECTS]!.id,
  title: `Fix the thread cache decode path for case ${i} and measure it in Hermes`,
  branch: i % 3 === 0 ? `t3/perf-${i}` : null,
  status: "idle" as const,
  itemCount: 40 + (i % 400),
  visibleItemCount: 30 + (i % 300),
  createdAt: DateTime.add(base, { minutes: -i * 37 }),
  updatedAt: DateTime.add(base, { minutes: -i * 11 }),
  lineage: { rootThreadId: ThreadId.make(`thread-${i}`), parentThreadId: null, relationshipToParent: null },
}));
const stored = {
  schemaVersion: ORCHESTRATION_CACHE_SCHEMA_VERSION,
  environmentId: EnvironmentId.make("environment-perf"),
  snapshot: { schemaVersion: 1, snapshotSequence: 99, projects, threads, archivedThreads: [] },
} as any;
const raw = Effect.runSync(makeStoredShellSnapshotEncoder({ yieldToHost: Effect.void })(stored));
const decoded = Effect.runSync(decodeStoredShellSnapshot(raw)) as any;
if (decoded.snapshot.threads.length !== THREADS) throw new Error("bad shell decode");
fs.writeFileSync(`${outDir}/shell-${THREADS}.data.js`, `globalThis.__PERF_SHELL = ${JSON.stringify(raw)};\n`);
console.log(JSON.stringify({ shellThreads: THREADS, shellJsonChars: raw.length }));
