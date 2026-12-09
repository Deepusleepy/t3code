// Markdown work per streaming update, using apps/mobile/src/lib/markdownDocument.ts unchanged.
// globalThis.__PERF_MD (the ~20 KB reply) and __PERF_VARIANT are prepended by run.sh.
import {
  markdownForNativeParsing,
  markdownForNativeRendering,
  markdownWithFileEmbeds,
  markdownWithInlineFileLinks,
  markdownWithTableBreaks,
  markdownWithTextDirection,
} from "../../apps/mobile/src/lib/markdownDocument.ts";
import { INLINE_CODE_FILE_LINK_REGEX } from "@t3tools/shared/markdownLinks";
import { now, out, stats } from "./harness.ts";

const g = globalThis as any;
const variant: string = g.__PERF_VARIANT; // "threadFeed" | "noFileEmbeds" | "memoTail" | "skipJs"
const contentKind: string = g.__PERF_CONTENT ?? "agent";
let md: string = g.__PERF_MD;
if (contentKind === "prose") {
  // Same reply with file-path code spans, tables and links stripped: the early-return-friendly case.
  md = md
    .split("\n")
    .filter((l) => !l.startsWith("|"))
    .join("\n")
    .replace(/`[^`\n]*\/[^`\n]*`/g, "the file")
    .replace(/\[([^\]]+)\]\([^)]+\)/g, "$1")
    .replace(/https?:\/\/\S+/g, "the issue");
}
const CHUNK = 50;
const fileEmbedLabel = (_href: string, _standalone: boolean) => "file";

/** What MobileEnrichedMarkdownText's useMemo computes before handing markdown to native (thread feed passes fileEmbedLabel). */
function threadFeedPipeline(text: string): string {
  const content = markdownWithInlineFileLinks(markdownForNativeParsing(text), INLINE_CODE_FILE_LINK_REGEX);
  const files = markdownWithFileEmbeds(content, fileEmbedLabel);
  return markdownWithTextDirection(markdownWithTableBreaks(files.markdown));
}
/** The branch without fileEmbedLabel. */
function noFileEmbedsPipeline(text: string): string {
  return markdownWithTextDirection(markdownForNativeRendering(text, INLINE_CODE_FILE_LINK_REGEX));
}

/** Last offset where a top-level block ends (blank line outside a fence) at or before `text.length`. */
function lastClosedBoundary(text: string, from: number, fenceState: { open: string | null; pos: number; boundary: number }) {
  // Incremental line scan from the previous scan position.
  let pos = fenceState.pos;
  while (true) {
    const nl = text.indexOf("\n", pos);
    if (nl === -1) break;
    const line = text.slice(pos, nl);
    const fence = /^ {0,3}(`{3,}|~{3,})/.exec(line);
    if (fence) {
      if (fenceState.open === null) fenceState.open = fence[1]![0]!;
      else if (fence[1]![0] === fenceState.open) fenceState.open = null;
    } else if (fenceState.open === null && line.trim() === "") {
      fenceState.boundary = nl + 1;
    }
    pos = nl + 1;
  }
  fenceState.pos = pos;
  return Math.max(from, fenceState.boundary);
}

function makeMemoTail() {
  let closedOut = "";
  let closedEnd = 0;
  const fs = { open: null as string | null, pos: 0, boundary: 0 };
  return (text: string) => {
    const boundary = lastClosedBoundary(text, closedEnd, fs);
    if (boundary > closedEnd) {
      // Newly closed blocks: run the real pipeline on them once and keep the result.
      closedOut += threadFeedPipeline(text.slice(closedEnd, boundary));
      closedEnd = boundary;
    }
    return closedOut + threadFeedPipeline(text.slice(closedEnd));
  };
}

function runStream(makeUpdate: () => (text: string) => string): number[] {
  const update = makeUpdate();
  const times: number[] = [];
  let sink = 0;
  for (let end = CHUNK; ; end += CHUNK) {
    const text = md.slice(0, Math.min(end, md.length));
    const t = now();
    sink += update(text).length;
    times.push(now() - t);
    if (end >= md.length) break;
  }
  g.__sink = sink;
  return times;
}

const makers: Record<string, () => (text: string) => string> = {
  threadFeed: () => threadFeedPipeline,
  noFileEmbeds: () => noFileEmbedsPipeline,
  memoTail: makeMemoTail,
  // Native parse: JS hands the raw string to native; only the prop pass remains in JS.
  skipJs: () => (text: string) => text,
};
const maker = makers[variant];
if (!maker) throw new Error("unknown variant " + variant);

const TARGETS = [2000, 10000, 20000];
const updateLen = (i: number) => Math.min((i + 1) * CHUNK, md.length);
/** Mean per-update ms over the updates whose length is within ±250 chars of target. */
const around = (times: number[], target: number) => {
  const xs = times.filter((_, i) => Math.abs(updateLen(i) - target) <= 250);
  return xs.reduce((a, b) => a + b, 0) / xs.length;
};

const PASSES = 20;
const cold = runStream(maker);
runStream(maker); // warmup pass
const passes: number[][] = [];
for (let p = 0; p < PASSES; p++) passes.push(runStream(maker));
const sum = (xs: number[]) => xs.reduce((a, b) => a + b, 0);
const res: any = {
  name: `markdown.${variant}.${contentKind}`,
  mdChars: md.length,
  updates: cold.length,
  chunkChars: CHUNK,
  coldStreamTotalMs: sum(cold),
  streamTotalMs: stats(passes.map(sum)),
  maxSingleUpdateMs: stats(passes.map((t) => Math.max(...t))),
  updatesOver16_6ms: stats(passes.map((t) => t.filter((x) => x > 16.6).length)),
  perUpdate: {} as Record<string, unknown>,
};
for (const target of TARGETS) {
  res.perUpdate[`${target / 1000}KB`] = {
    coldMs: around(cold, target),
    warm: stats(passes.map((t) => around(t, target))),
  };
}
// Fidelity check of the alternative against the real pipeline on the final text.
{
  const update = maker();
  let last = "";
  for (let end = CHUNK; ; end += CHUNK) {
    last = update(md.slice(0, Math.min(end, md.length)));
    if (end >= md.length) break;
  }
  const reference = threadFeedPipeline(md);
  res.finalOutputChars = last.length;
  res.referenceOutputChars = reference.length;
  res.finalOutputEqualsReference = last === reference;
}
out("RESULT " + JSON.stringify(res));
