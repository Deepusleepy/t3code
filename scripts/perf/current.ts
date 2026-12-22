/**
 * Time to current: when the app first drew a model that matched the host, and whether it stayed
 * right. A benchmark build numbers each drawn frame, logs it as `*_drawn` once it was shown and then
 * what it held as `*_rows`; the truth it is held against comes from the host's own database.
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

export interface ShownMessage {
  readonly id: string;
  readonly length: number;
  readonly digest: string;
}

export interface ThreadFrame {
  readonly atUs: number;
  readonly current: boolean;
  readonly shown: ReadonlyArray<ShownMessage>;
}

export interface ListFrame {
  readonly atUs: number;
  readonly rows: ReadonlyArray<{ readonly id: string; readonly title: string }>;
}

const fieldOf = (text: string, name: string) =>
  new RegExp(`\\b${name}=(\\S*)`).exec(text)?.[1] ?? "";
const entriesOf = (text: string, name: string) =>
  fieldOf(text, name)
    .split(",")
    .filter(Boolean)
    .map((entry) => entry.split(":"));

/** One frame of one process; a restarted app counts from one again. */
const frameOf = (line: LogLine) =>
  `${/^\s*(\d+)/.exec(line.text)?.[1] ?? ""}#${fieldOf(line.text, "frame")}`;

/** What a frame held is logged after it was shown, so its time is the drawing's and not that line's. */
function drawn(lines: ReadonlyArray<LogLine>, kind: "thread" | "list", threadId?: string) {
  const at = new Map<string, number>();
  const frames: Array<{ readonly atUs: number; readonly text: string }> = [];
  for (const line of lines) {
    if (threadId !== undefined && fieldOf(line.text, "thread") !== threadId) continue;
    if (line.text.includes(`: ${kind}_drawn `)) at.set(frameOf(line), line.atUs);
    else if (line.text.includes(`: ${kind}_rows `)) {
      const atUs = at.get(frameOf(line));
      if (atUs !== undefined) frames.push({ atUs, text: line.text });
    }
  }
  return frames;
}

/** Frames that were drawn and left no complete record: a hole in the numbers, or no line with what they held. */
export function skippedFrames(lines: ReadonlyArray<LogLine>): number {
  const numbers = new Map<string, Set<number>>();
  const held = new Set<string>();
  for (const line of lines) {
    if (/: (thread|list)_rows /.test(line.text)) held.add(frameOf(line));
    if (!/: (thread|list)_drawn /.test(line.text)) continue;
    const [process, number] = frameOf(line).split("#");
    numbers.set(process!, (numbers.get(process!) ?? new Set()).add(Number(number)));
  }
  let skipped = 0;
  for (const [process, seen] of numbers) {
    skipped += Math.max(...seen) - Math.min(...seen) + 1 - seen.size;
    for (const number of seen) if (!held.has(`${process}#${number}`)) skipped += 1;
  }
  return skipped;
}

export const threadFrames = (lines: ReadonlyArray<LogLine>, threadId: string): ThreadFrame[] =>
  drawn(lines, "thread", threadId).map(({ atUs, text }) => ({
    atUs,
    current: fieldOf(text, "status") === "Current",
    shown: entriesOf(text, "messages").map(([id, length, digest]) => ({
      id: id!,
      length: Number(length),
      digest: digest!,
    })),
  }));

export const listFrames = (lines: ReadonlyArray<LogLine>): ListFrame[] =>
  drawn(lines, "list").map(({ atUs, text }) => ({
    atUs,
    rows: entriesOf(text, "threads").map(([id, title]) => ({ id: id!, title: title! })),
  }));

const LAST_TURN = 2;

/**
 * What is wrong with the messages of a frame, or null. A chat opens with its newest turns only, so
 * a right one is exactly the end of what the host has, and at least the last prompt and its reply.
 */
export function threadMistake(frame: ThreadFrame, host: ReadonlyArray<HostMessage>): string | null {
  const standing = host.filter((message) => message.stands);
  const count = Math.max(frame.shown.length, Math.min(LAST_TURN, standing.length));
  if (count > standing.length)
    return `${count} messages in the model, the host has ${standing.length}`;
  const owed = standing.slice(standing.length - count);
  if (frame.shown.length < count) return `${frame.shown.length} of ${count} messages`;
  const wrong = owed.findIndex((message, index) => {
    const shown = frame.shown[index]!;
    return (
      shown.id !== markName(message.id) ||
      shown.length !== message.length ||
      shown.digest !== message.digest
    );
  });
  if (wrong < 0) return null;
  return frame.shown[wrong]!.id === markName(owed[wrong]!.id)
    ? `message ${wrong + 1} of ${count} has other text`
    : `message ${wrong + 1} of ${count} is not the one the host has there`;
}

export interface TimeToCurrent {
  readonly ok: boolean;
  readonly reason?: string;
  readonly currentMs: number | null;
  /** How long a wrong model on screen said it was current; null when this could not be measured. */
  readonly wronglyCurrentMs: number | null;
  /** How many messages or rows the first right frame was checked on. */
  readonly checked: number;
  readonly skippedFrames: number;
}

const ms = (us: number) => Math.round(us / 100) / 10;

export interface ThreadRun {
  readonly startUs: number;
  /** When the app was on screen again; what it held from before counts from then on. */
  readonly visibleUs?: number;
  readonly endUs: number;
  readonly atStart: ReadonlyArray<HostMessage>;
  readonly atEnd: ReadonlyArray<HostMessage>;
}

export function threadTimeToCurrent(
  lines: ReadonlyArray<LogLine>,
  threadId: string,
  run: ThreadRun,
): TimeToCurrent {
  const frames = threadFrames(lines, threadId);
  const visibleUs = run.visibleUs ?? run.startUs;
  const carried = frames.findLast((frame) => frame.atUs < run.startUs);
  const standing = [
    ...(carried ? [{ ...carried, atUs: visibleUs }] : []),
    ...frames.filter((frame) => frame.atUs >= run.startUs),
  ];
  const right = (frame: ThreadFrame) => frame.current && !threadMistake(frame, run.atStart);
  const reached = standing.find(right);
  const skipped = skippedFrames(lines);
  const wrongUs = standing.reduce((sum, frame, index) => {
    const lies =
      frame.current && threadMistake(frame, run.atStart) && threadMistake(frame, run.atEnd);
    const untilUs = standing[index + 1]?.atUs ?? run.endUs;
    return lies ? sum + Math.max(0, untilUs - Math.max(frame.atUs, visibleUs)) : sum;
  }, 0);
  const result = {
    currentMs: reached ? ms(reached.atUs - run.startUs) : null,
    wronglyCurrentMs: skipped || !standing.length ? null : ms(wrongUs),
    checked: reached?.shown.length ?? 0,
    skippedFrames: skipped,
  };
  const failed = (reason: string) => ({ ...result, ok: false, reason });
  const last = standing.at(-1);
  if (!last) return failed("the thread was never drawn");
  if (carried && right(carried))
    return failed("it was already current when the clock started, so nothing was measured");
  if (!reached)
    return failed(
      `never right: ${threadMistake(last, run.atStart) ?? "the messages match but it never said current"}${last.current ? ", and it said it was current" : ""}`,
    );
  if (!last.current) return failed("the last frame was not current");
  const mistake = threadMistake(last, run.atEnd);
  return mistake ? failed(`the last frame was wrong: ${mistake}`) : { ...result, ok: true };
}

export interface ListTruth {
  readonly changed: ReadonlyArray<string>;
  readonly renamed: { readonly id: string; readonly title: string };
  /** Every listed thread of the host. */
  readonly titles: ReadonlyMap<string, string>;
}

/** What is wrong with the logged rows of a list, or null: the changed threads on top, and every title. */
export function listMistake(frame: ListFrame, truth: ListTruth): string | null {
  const titles = new Map([...truth.titles].map(([id, title]) => [markName(id), markName(title)]));
  const changed = new Set(truth.changed.map(markName));
  if (frame.rows.length < changed.size)
    return `${frame.rows.length} rows logged, ${changed.size} threads changed`;
  if (new Set(frame.rows.map((row) => row.id)).size !== frame.rows.length)
    return "a thread is listed twice";
  const top = new Set(frame.rows.slice(0, changed.size).map((row) => row.id));
  const missing = [...changed].filter((id) => !top.has(id)).length;
  if (missing) return `${missing} of ${changed.size} changed threads are not on top`;
  const wrong = frame.rows.filter((row) => titles.get(row.id) !== row.title);
  if (wrong.some((row) => row.id === markName(truth.renamed.id)))
    return `"${truth.renamed.title}" still has its old title`;
  return wrong.length
    ? `${wrong.length} of ${frame.rows.length} rows have a title the host does not`
    : null;
}

export function listTimeToCurrent(
  lines: ReadonlyArray<LogLine>,
  startUs: number,
  truth: ListTruth,
): TimeToCurrent {
  const all = listFrames(lines);
  const carried = all.findLast((frame) => frame.atUs < startUs);
  const frames = all.filter((frame) => frame.atUs >= startUs);
  const reached = frames.find((frame) => !listMistake(frame, truth));
  const result = {
    currentMs: reached ? ms(reached.atUs - startUs) : null,
    wronglyCurrentMs: null,
    checked: reached?.rows.length ?? 0,
    skippedFrames: skippedFrames(lines),
  };
  const failed = (reason: string) => ({ ...result, ok: false, reason });
  const last = frames.at(-1);
  if (carried && !listMistake(carried, truth))
    return failed("the list was already right when the clock started, so nothing was measured");
  if (!last) return failed("no list was drawn");
  const mistake = listMistake(last, truth);
  if (mistake) return failed(`${reached ? "the last list was wrong" : "never right"}: ${mistake}`);
  return { ...result, ok: true };
}
