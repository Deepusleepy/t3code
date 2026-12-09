// Deterministic, realistic-looking agent content (markdown replies, command output, diffs).
export function rng(seed: number) {
  let s = seed >>> 0 || 1;
  return () => {
    s ^= s << 13;
    s ^= s >>> 17;
    s ^= s << 5;
    return (s >>> 0) / 4294967296;
  };
}
export type Rand = ReturnType<typeof rng>;
const pick = <T>(r: Rand, xs: readonly T[]): T => xs[Math.floor(r() * xs.length)]!;

const FILES = [
  "apps/mobile/src/features/threads/ThreadFeed.tsx",
  "packages/client-runtime/src/platform/threadCacheEncoding.ts",
  "apps/server/src/orchestration-v2/ThreadStream.ts",
  "packages/contracts/src/orchestrationV2.ts",
  "apps/mobile/src/lib/markdownDocument.ts",
  "apps/web/src/components/ChatView.tsx",
  "packages/shared/src/markdownLinks.ts",
  "apps/mobile/src/connection/environment-cache-store.ts",
  "packages/client-runtime/src/state/orchestrationV2Projection.ts",
  "apps/server/src/provider/codex/CodexAdapter.ts",
];
const WORDS =
  "the projection reducer keeps unchanged rows by reference so the encoder can reuse cached rows when a thread grows while streaming and only new items are encoded again before the cache write yields to the host timer between chunks of rows this keeps the main thread responsive but a cold decode still walks every row through the schema".split(
    " ",
  );

function sentence(r: Rand, min = 8, max = 22): string {
  const n = min + Math.floor(r() * (max - min));
  const parts: string[] = [];
  for (let i = 0; i < n; i++) {
    let w = pick(r, WORDS);
    const roll = r();
    if (roll < 0.04) w = "`" + pick(r, FILES) + ":" + (1 + Math.floor(r() * 900)) + "`";
    else if (roll < 0.07) w = "**" + w + "**";
    else if (roll < 0.09) w = "`" + w + "()`";
    parts.push(w);
  }
  const s = parts.join(" ");
  return s[0]!.toUpperCase() + s.slice(1) + ".";
}
function paragraph(r: Rand): string {
  const n = 2 + Math.floor(r() * 4);
  return Array.from({ length: n }, () => sentence(r)).join(" ");
}
function codeBlock(r: Rand): string {
  const kind = pick(r, ["ts", "bash", "diff", "json"] as const);
  if (kind === "bash")
    return "```bash\npnpm --filter @t3tools/mobile test -- threadCache\nrg -n \"decodeStoredThreadSnapshot\" packages apps\n```";
  if (kind === "json")
    return '```json\n{\n  "schemaVersion": 8,\n  "threadId": "thread-' + Math.floor(r() * 1e6) + '",\n  "turnItemCount": ' + Math.floor(r() * 3000) + "\n}\n```";
  if (kind === "diff")
    return "```diff\n-  const stored = yield* decodeCompatible(raw);\n+  const stored = yield* decodeCompatible(raw).pipe(\n+    Effect.withSpan(\"ThreadCache.decode\"),\n+  );\n   if (!(\"turnItemsOmitLocalVisible\" in stored.snapshot)) return stored;\n```";
  const lines = 4 + Math.floor(r() * 10);
  const body: string[] = [];
  for (let i = 0; i < lines; i++) {
    body.push(
      pick(r, [
        "const rows = projection.visibleTurnItems.slice(-80);",
        "export function decodeWindow(raw: string, limit: number) {",
        "  return Schema.decodeUnknownSync(Row)(JSON.parse(raw));",
        "}",
        "for (const row of rows) cache.set(row.sourceItemId, row);",
        "if (length > maxJsonLength) return Option.none();",
        "yield* Effect.sleep(\"2 millis\");",
        "  // keep the encoded row so the next save can reuse it",
      ]),
    );
  }
  return "```ts\n" + body.join("\n") + "\n```";
}
function list(r: Rand, ordered: boolean): string {
  const n = 3 + Math.floor(r() * 4);
  return Array.from({ length: n }, (_, i) => (ordered ? `${i + 1}. ` : "- ") + sentence(r, 6, 14)).join("\n");
}
function table(r: Rand): string {
  const rows = 3 + Math.floor(r() * 4);
  const out = ["| File | Change | Lines |", "| --- | --- | ---: |"];
  for (let i = 0; i < rows; i++)
    out.push(`| \`${pick(r, FILES)}\` | ${pick(r, ["refactor", "fix", "test", "docs"])} | ${Math.floor(r() * 300)} |`);
  return out.join("\n");
}
/** A markdown reply of roughly `targetChars` characters, made of mixed blocks. */
export function markdownReply(r: Rand, targetChars: number): string {
  const blocks: string[] = [];
  let len = 0;
  let i = 0;
  while (len < targetChars) {
    let b: string;
    if (i === 0) b = paragraph(r);
    else {
      const roll = r();
      if (roll < 0.12) b = "## " + sentence(r, 3, 7).replace(/\.$/, "");
      else if (roll < 0.42) b = paragraph(r);
      else if (roll < 0.58) b = list(r, false);
      else if (roll < 0.66) b = list(r, true);
      else if (roll < 0.84) b = codeBlock(r);
      else if (roll < 0.92) b = table(r);
      else if (roll < 0.96) b = "> " + sentence(r);
      else b = `See [the docs](https://github.com/pingdotgg/t3code/blob/main/${pick(r, FILES)}) and https://example.com/issue/${Math.floor(r() * 9000)} for details.`;
    }
    blocks.push(b);
    len += b.length + 2;
    i++;
  }
  return blocks.join("\n\n");
}
export function commandOutput(r: Rand, maxChars: number): string {
  const lines: string[] = [];
  let len = 0;
  while (len < maxChars) {
    const l = pick(r, [
      ` ✓ ${pick(r, FILES).replace(/\.tsx?$/, ".test.ts")} (${Math.floor(r() * 40)} tests) ${Math.floor(r() * 900)}ms`,
      `${pick(r, FILES)}:${Math.floor(r() * 900)}:  const stored = yield* decodeCompatible(raw);`,
      `src/${pick(r, WORDS)}.ts(${Math.floor(r() * 300)},${Math.floor(r() * 40)}): error TS2345: Argument of type 'string' is not assignable.`,
      `  ${pick(r, WORDS)} ${pick(r, WORDS)} ${pick(r, WORDS)} ${Math.floor(r() * 1e5)}`,
    ]);
    lines.push(l);
    len += l.length + 1;
  }
  return lines.join("\n");
}
export function unifiedDiff(r: Rand, file: string): string {
  const out = [`--- a/${file}`, `+++ b/${file}`];
  const hunks = 1 + Math.floor(r() * 3);
  for (let h = 0; h < hunks; h++) {
    const start = 1 + Math.floor(r() * 500);
    out.push(`@@ -${start},7 +${start},8 @@`);
    for (let i = 0; i < 7; i++) {
      const line = "  " + sentence(r, 4, 10).replace(/\.$/, ";");
      const roll = r();
      out.push((roll < 0.2 ? "-" : roll < 0.45 ? "+" : " ") + line);
    }
  }
  return out.join("\n");
}
export const FILE_PATHS = FILES;
export const pickFrom = pick;
