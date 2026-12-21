// oxlint-disable effecttsgo/node-builtin-import, effecttsgo/global-date -- host-side benchmark fixture: writes a database of invented threads while no server has it open.
/**
 * A database of several gigabytes made of invented threads. A few model threads are written by a
 * real server through real dispatch; `growDatabase` then copies their rows under new names until
 * the file is as large as asked. Nothing in it comes from anyone's chats.
 */
import * as NodeFS from "node:fs";
import * as NodePath from "node:path";
import * as NodeSqlite from "node:sqlite";

import { RICH_REPLIES, userText } from "./fixtures.ts";

export const LARGE_THREADS = {
  agent: "large-agent",
  opened: "large-opened",
  bulky: "seed-bulky-0000",
  "rich-text-5k": "large-rich-text-5k",
  "rich-text-20k": "large-rich-text-20k",
  "rich-text-80k": "large-rich-text-80k",
  "rich-long-code": "large-rich-long-code",
  "rich-wide-table": "large-rich-wide-table",
} as const;

export interface ModelThread {
  readonly id: string;
  readonly title: string;
  readonly prompts: ReadonlyArray<string>;
}

const work = (turns: number, steps: number, bytes: number, seed: number) =>
  Array.from(
    { length: turns },
    (_, turn) => `${userText(seed + turn)} [[eval:steps:${steps}:${bytes}:0]]`,
  );

interface CopiedThread extends ModelThread {
  readonly copies: number;
}

const COPIED: ReadonlyArray<CopiedThread> = [
  {
    id: LARGE_THREADS.bulky,
    title: "Title bulky 0000",
    copies: 60,
    prompts: work(10, 150, 12_000, 20),
  },
  {
    id: "seed-mid00-0000",
    title: "Title mid00 0000",
    copies: 100,
    prompts: work(12, 50, 10_000, 60),
  },
  {
    id: "seed-small-0000",
    title: "Title small 0000",
    copies: 140,
    prompts: work(5, 20, 6_000, 90),
  },
];

/** Written last, so they are the newest threads of the list. */
const OPENED: ReadonlyArray<ModelThread> = [
  ...Object.keys(RICH_REPLIES).map((kind) => ({
    id: `large-rich-${kind}`,
    title: `Rich replies ${kind}`,
    prompts: Array.from(
      { length: 6 },
      (_, turn) => `${userText(200 + turn)} [[eval:rich:${kind}]]`,
    ),
  })),
  { id: LARGE_THREADS.opened, title: "Opened thread", prompts: work(4, 30, 8_000, 300) },
  { id: LARGE_THREADS.agent, title: "Agent at work", prompts: work(6, 100, 8_000, 400) },
];

export const MODEL_THREADS: ReadonlyArray<ModelThread> = [...COPIED, ...OPENED];

/** Triggers fill these from the rows they count. */
const DERIVED = /_(counts|ordinal_buckets)$|search/;

/** Everything that names one thread and nothing else: its own ids, its sessions, its hashes. */
const NAMES =
  /seed-\w{5}-0000|Title \w{5} 0000|perf-session-\d+-\d{4}|(?<=(?:provider-thread|node:run|run-attempt):)[\w-]{22}|[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}|\d{4}-\d\d-\d\dT\d\d(?=:)/g;

type Row = Record<string, null | number | bigint | string | Uint8Array>;

function renamer(copy: number, hoursEarlier: number, projectId: string) {
  const mark = copy.toString(16).padStart(3, "0");
  const known = new Map<string, string>();
  const rename = (name: string) => {
    if (name === projectId) return name;
    if (/^\d{4}-\d\d-\d\dT/.test(name))
      return new Date(Date.parse(`${name}:00:00Z`) - hoursEarlier * 3_600_000)
        .toISOString()
        .slice(0, 13);
    if (name.startsWith("Title "))
      return `${userText(copy * 11)
        .split(" ")
        .slice(0, 6)
        .join(" ")} ${copy}`;
    return /^(seed-|perf-session-)/.test(name)
      ? `${name.slice(0, -4)}c${mark}`
      : `c${mark}${name.slice(4)}`;
  };
  return (text: string) =>
    text.replace(NAMES, (name) => {
      let renamed = known.get(name);
      if (renamed === undefined) known.set(name, (renamed = rename(name)));
      return renamed;
    });
}

export interface LargeFixtureSize {
  readonly threads: number;
  readonly events: number;
  readonly bytes: number;
}

export function growDatabase(file: string, projectId: string, scale: number): LargeFixtureSize {
  const db = new NodeSqlite.DatabaseSync(file);
  db.exec("PRAGMA journal_mode = OFF; PRAGMA synchronous = OFF; PRAGMA cache_size = -200000;");
  const tables = (
    db
      .prepare(
        "SELECT name FROM sqlite_master WHERE type = 'table' AND (name LIKE 'orchestration_v2_%' OR name IN ('orchestration_events', 'orchestration_command_receipts'))",
      )
      .all() as Array<{ name: string }>
  )
    .map((table) => table.name)
    .filter((name) => !DERIVED.test(name) && !name.endsWith("_metadata"));
  const plans = tables.flatMap((table) => {
    const columns = (
      db.prepare(`PRAGMA table_info("${table}")`).all() as Array<{ name: string }>
    ).map((column) => column.name);
    const owner = ["thread_id", "stream_id", "aggregate_id"].find((name) => columns.includes(name));
    if (!owner) return [];
    const kept = columns.filter(
      (name) => !(table === "orchestration_events" && name === "sequence"),
    );
    return [
      {
        read: db.prepare(
          `SELECT ${kept.join(", ")} FROM "${table}" WHERE ${owner} = ? ORDER BY rowid`,
        ),
        write: db.prepare(
          `INSERT INTO "${table}" (${kept.join(", ")}) VALUES (${kept.map(() => "?").join(", ")})`,
        ),
        kept,
      },
    ];
  });
  const copies = COPIED.flatMap((model) =>
    Array.from({ length: Math.max(1, Math.round(model.copies * scale)) }, () => model),
  );
  const spread = copies
    .map((model, index) => ({ model, order: (index * 7919) % copies.length }))
    .sort((left, right) => left.order - right.order);
  spread.forEach(({ model }, index) => {
    const rename = renamer(index + 1, 1 + (copies.length - index) * 2, projectId);
    db.exec("BEGIN");
    for (const { read, write, kept } of plans)
      for (const row of read.iterate(model.id) as Iterable<Row>)
        write.run(
          ...kept.map((column) => {
            const value = row[column]!;
            return typeof value === "string" ? rename(value) : value;
          }),
        );
    db.exec("COMMIT");
  });
  db.exec(
    "UPDATE orchestration_v2_projection_metadata SET last_sequence = (SELECT MAX(sequence) FROM orchestration_events)",
  );
  const one = (sql: string) => Number((db.prepare(sql).get() as { n: number }).n);
  const size = {
    threads: one("SELECT COUNT(*) AS n FROM orchestration_v2_projection_threads"),
    events: one("SELECT COUNT(*) AS n FROM orchestration_events"),
  };
  db.exec("PRAGMA journal_mode = WAL");
  db.close();
  return { ...size, bytes: NodeFS.statSync(file).size };
}

export const freeBytes = (directory: string) => {
  const stats = NodeFS.statfsSync(NodePath.dirname(directory));
  return stats.bavail * stats.bsize;
};
