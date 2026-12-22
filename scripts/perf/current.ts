/**
 * Time to current: when the screen first showed everything the host had, and whether it was right.
 * A benchmark build logs each drawn model as `thread_drawn` and then what it held as `thread_rows`;
 * the truth it is held against comes from the host's own database.
 */
import type { HostMessage } from "./large-host.ts";
import type { LogLine } from "./phone.ts";

/** The name a mark gives a string: Java's `String.hashCode` in hex. */
export function markName(text: string): string {
  let hash = 0;
  for (let index = 0; index < text.length; index++)
    hash = (Math.imul(hash, 31) + text.charCodeAt(index)) | 0;
  return (hash >>> 0).toString(16);
}

export interface ThreadFrame {
  readonly atUs: number;
  readonly current: boolean;
  readonly shown: ReadonlyMap<string, number>;
}

export interface ListFrame {
  readonly atUs: number;
  readonly rows: ReadonlyArray<{ readonly id: string; readonly title: string }>;
}

const fieldOf = (text: string, name: string) =>
  new RegExp(`\\b${name}=(\\S*)`).exec(text)?.[1] ?? "";

/** What a frame held is logged after it was drawn, so its time is the draw's and not the log line's. */
function drawn(lines: ReadonlyArray<LogLine>, kind: "thread" | "list", threadId?: string) {
  const at = new Map<string, number>();
  const frames: Array<{ readonly atUs: number; readonly text: string }> = [];
  for (const line of lines) {
    if (!line.text.includes(`T3Perf`)) continue;
    if (threadId !== undefined && fieldOf(line.text, "thread") !== threadId) continue;
    const revision = fieldOf(line.text, "revision");
    if (line.text.includes(`${kind}_drawn `)) at.set(revision, line.atUs);
    else if (line.text.includes(`${kind}_rows `))
      frames.push({ atUs: at.get(revision) ?? line.atUs, text: line.text });
  }
  return frames;
}

export const threadFrames = (lines: ReadonlyArray<LogLine>, threadId: string): ThreadFrame[] =>
  drawn(lines, "thread", threadId).map(({ atUs, text }) => ({
    atUs,
    current: fieldOf(text, "status") === "Current",
    shown: new Map(
      fieldOf(text, "messages")
        .split(",")
        .filter(Boolean)
        .map((entry) => {
          const [id, length] = entry.split(":");
          return [id!, Number(length)] as const;
        }),
    ),
  }));

export const listFrames = (lines: ReadonlyArray<LogLine>): ListFrame[] =>
  drawn(lines, "list").map(({ atUs, text }) => ({
    atUs,
    rows: fieldOf(text, "threads")
      .split(",")
      .filter(Boolean)
      .map((entry) => {
        const [id, title] = entry.split(":");
        return { id: id!, title: title! };
      }),
  }));

const LAST_TURN = 2;

/**
 * What a frame owes: a chat opens with its newest turns only, so everything the host has from the
 * oldest message on screen, and never less than the last prompt and its reply.
 */
function owed(frame: ThreadFrame, messages: ReadonlyArray<HostMessage>): HostMessage[] {
  const standing = messages.filter((message) => message.stands);
  const oldest = standing.findIndex((message) => frame.shown.has(markName(message.id)));
  const from = Math.max(0, standing.length - LAST_TURN);
  return standing.slice(oldest < 0 ? from : Math.min(oldest, from));
}

const has = (frame: ThreadFrame, message: HostMessage) =>
  (frame.shown.get(markName(message.id)) ?? -1) >= message.length;

export interface TimeToCurrent {
  readonly ok: boolean;
  readonly reason?: string;
  readonly currentMs: number | null;
  /** How long the screen said it was current while it lacked something. */
  readonly wronglyCurrentMs: number;
}

const ms = (us: number) => Math.round(us / 100) / 10;

export function threadTimeToCurrent(
  frames: ReadonlyArray<ThreadFrame>,
  startUs: number,
  atStart: ReadonlyArray<HostMessage>,
  atEnd: ReadonlyArray<HostMessage>,
): TimeToCurrent {
  const before = frames.findLast((frame) => frame.atUs < startUs);
  const after = [
    ...(before ? [{ ...before, atUs: startUs }] : []),
    ...frames.filter((frame) => frame.atUs >= startUs),
  ];
  const reached = after.find(
    (frame) => frame.current && owed(frame, atStart).every((message) => has(frame, message)),
  );
  const claimed = after.find((frame) => frame.current);
  const wronglyCurrentMs =
    claimed && claimed !== reached ? ms((reached?.atUs ?? after.at(-1)!.atUs) - claimed.atUs) : 0;
  const result = { currentMs: reached ? ms(reached.atUs - startUs) : null, wronglyCurrentMs };
  if (!reached) {
    const last = after.at(-1);
    const wanted = last ? owed(last, atStart) : [];
    const missing = last ? wanted.filter((message) => !has(last, message)).length : "all";
    return {
      ...result,
      ok: false,
      reason: `never current: ${missing} of ${wanted.length} messages missing${last?.current ? " though it said current" : ""}`,
    };
  }
  const wrong = finalMistake(after.at(-1)!, atEnd);
  return wrong ? { ...result, ok: false, reason: wrong } : { ...result, ok: true };
}

/** What is wrong with the last screen of a run, against what the host holds once it is quiet. */
function finalMistake(frame: ThreadFrame, host: ReadonlyArray<HostMessage>): string | null {
  if (!frame.current) return "the last screen was not current";
  const known = new Set(host.map((message) => markName(message.id)));
  const strangers = [...frame.shown.keys()].filter((id) => !known.has(id));
  if (strangers.length) return `${strangers.length} messages on screen that the host does not have`;
  const wanted = owed(frame, host);
  const wrong = wanted.filter(
    (message) => frame.shown.get(markName(message.id)) !== message.length,
  );
  if (wrong.length)
    return `${wrong.length} of the last ${wanted.length} messages missing or cut short`;
  const order = [...frame.shown.keys()].filter((id) =>
    wanted.some((message) => markName(message.id) === id),
  );
  return order.every((id, index) => id === markName(wanted[index]!.id))
    ? null
    : "messages out of order";
}

export interface ListTruth {
  readonly changed: ReadonlyArray<string>;
  readonly renamed: { readonly id: string; readonly title: string };
}

/** The list is current once it shows the last thing that changed and every changed thread on top. */
export function listTimeToCurrent(
  frames: ReadonlyArray<ListFrame>,
  startUs: number,
  truth: ListTruth,
): TimeToCurrent {
  const changed = new Set(truth.changed.map(markName));
  const [id, title] = [markName(truth.renamed.id), markName(truth.renamed.title)];
  const complete = (frame: ListFrame) => {
    const top = frame.rows.slice(0, changed.size);
    const renamed = frame.rows.find((row) => row.id === id);
    return (
      top.length > 0 &&
      top.every((row) => changed.has(row.id)) &&
      (renamed ? renamed.title === title : changed.size > frame.rows.length)
    );
  };
  const reached = frames.find((frame) => frame.atUs >= startUs && complete(frame));
  if (!reached)
    return {
      ok: false,
      reason: "the list never showed all that changed",
      currentMs: null,
      wronglyCurrentMs: 0,
    };
  const last = frames.at(-1)!;
  const result = { currentMs: ms(reached.atUs - startUs), wronglyCurrentMs: 0 };
  return complete(last)
    ? { ...result, ok: true }
    : { ...result, ok: false, reason: "the last list was wrong" };
}
