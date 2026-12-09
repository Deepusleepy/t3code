// Per-pass cost of the thread-feed markdown pipeline (EnrichedMarkdownText useMemo, fileEmbedLabel
// branch) on a prefix of the ~20 KB reply. globalThis.__PERF_MD is prepended by run.sh.
import {
  markdownForNativeParsing,
  markdownWithFileEmbeds,
  markdownWithInlineFileLinks,
  markdownWithTableBreaks,
  markdownWithTextDirection,
} from "../../apps/mobile/src/lib/markdownDocument.ts";
import { INLINE_CODE_FILE_LINK_REGEX } from "@t3tools/shared/markdownLinks";
import { now, out, stats } from "./harness.ts";

const g = globalThis as any;
const md: string = g.__PERF_MD;
const fileEmbedLabel = (_href: string, _standalone: boolean) => "file";
const ITERS = 20;

for (const len of [2000, 10000, 20000]) {
  const base = md.slice(0, Math.min(len, md.length));
  // markdownDocument.ts keeps a one-entry parse cache (lastParse); alternate two texts so every
  // iteration starts with a miss, as each streaming update does, while passes inside one
  // pipeline call still share the parse the way they do in the app.
  const variants = [base, base + "\n"];
  const t: Record<string, number[]> = { parsing: [], inlineFileLinks: [], fileEmbeds: [], tableBreaks: [], textDirection: [], total: [] };
  for (let i = 0; i < ITERS + 2; i++) {
    const text = variants[i % 2]!;
    let a = now();
    const p = markdownForNativeParsing(text);
    let b = now();
    const l = markdownWithInlineFileLinks(p, INLINE_CODE_FILE_LINK_REGEX);
    let c = now();
    const f = markdownWithFileEmbeds(l, fileEmbedLabel);
    let d = now();
    const tb = markdownWithTableBreaks(f.markdown);
    let e = now();
    const td = markdownWithTextDirection(tb);
    let z = now();
    g.__sink = td.length;
    if (i < 2) continue; // first (cold) and one warmup pass not recorded
    t.parsing!.push(b - a);
    t.inlineFileLinks!.push(c - b);
    t.fileEmbeds!.push(d - c);
    t.tableBreaks!.push(e - d);
    t.textDirection!.push(z - e);
    t.total!.push(z - a);
  }
  const res: Record<string, unknown> = { name: `mdStages.${len}`, chars: base.length };
  for (const [k, v] of Object.entries(t)) {
    const s = stats(v);
    res[k] = { median: s.median, p90: s.p90, min: s.min, max: s.max, n: s.n };
  }
  out("STAGES " + JSON.stringify(res));
}
