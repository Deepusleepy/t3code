// @effect-diagnostics nodeBuiltinImport:off - deterministic perf-lab fixture text, plain functions.
/**
 * Deterministic content for the Android perf lab (scripts/perf). Everything here is a pure
 * function of its arguments so both apps see byte-identical threads.
 */

const WORDS =
  "the agent reads the module then edits the handler and runs the focused test before it writes a short summary of what changed and why the change keeps the public api stable while the cache warms and the list renders".split(
    " ",
  );

function words(count: number, seed: number): string {
  const out: string[] = [];
  for (let index = 0; index < count; index++)
    out.push(WORDS[(index * 7 + seed * 13) % WORDS.length]!);
  const text = out.join(" ");
  return text.charAt(0).toUpperCase() + text.slice(1);
}

/** A user prompt of a sentence or two. */
export function userText(seed: number): string {
  return `${words(14 + (seed % 9), seed)}. ${seed % 3 === 0 ? `Also check \`src/module${seed % 17}.ts\`.` : ""}`.trim();
}

/** An assistant reply of 250 to 900 bytes: paragraphs, sometimes a list or a short code block. */
export function assistantText(seed: number): string {
  const parts = [`${words(30 + (seed % 25), seed)}.`];
  if (seed % 4 === 1) {
    parts.push([1, 2, 3].map((n) => `- ${words(6 + ((seed + n) % 5), seed + n)}`).join("\n"));
  }
  if (seed % 5 === 2) {
    parts.push(
      [
        "```ts",
        `export function handler${seed}(input: Input): Output {`,
        `  const value = input.items.filter((item) => item.id !== ${seed});`,
        "  return { count: value.length, items: value };",
        "}",
        "```",
      ].join("\n"),
    );
  }
  parts.push(`${words(18 + (seed % 11), seed + 3)}.`);
  return parts.join("\n\n");
}

function table(seed: number): string {
  const rows = ["| Module | Change | Tests | Risk |", "| --- | --- | --- | --- |"];
  for (let row = 0; row < 6; row++) {
    rows.push(
      `| \`src/feature${seed}/part${row}.ts\` | ${words(5, seed + row)} | ${(seed * 7 + row * 3) % 40} passed | ${["low", "medium", "high"][(seed + row) % 3]} |`,
    );
  }
  return rows.join("\n");
}

function codeBlock(seed: number): string {
  const lang = ["ts", "tsx", "python", "rust", "bash"][seed % 5]!;
  const body: Record<string, string[]> = {
    ts: [
      `export async function loadThread${seed}(id: string): Promise<Thread> {`,
      "  const cached = await cache.read(id);",
      "  if (cached && cached.version === CURRENT_VERSION) return cached.thread;",
      '  const response = await client.request({ method: "thread.get", id });',
      "  await cache.write(id, { version: CURRENT_VERSION, thread: response.thread });",
      "  return response.thread;",
      "}",
    ],
    tsx: [
      `export function Row${seed}(props: { readonly title: string; readonly count: number }) {`,
      "  return (",
      '    <View className="flex-row items-center gap-2 px-4 py-3">',
      '      <Text className="font-semibold">{props.title}</Text>',
      '      <Text className="text-muted">{props.count} items</Text>',
      "    </View>",
      "  );",
      "}",
    ],
    python: [
      `def summarize_${seed}(rows: list[dict]) -> dict:`,
      "    totals = {}",
      "    for row in rows:",
      '        totals[row["kind"]] = totals.get(row["kind"], 0) + row["size"]',
      '    return {"count": len(rows), "totals": totals}',
    ],
    rust: [
      `pub fn checksum_${seed}(bytes: &[u8]) -> u32 {`,
      "    bytes.iter().fold(0u32, |acc, b| acc.rotate_left(5) ^ u32::from(*b))",
      "}",
    ],
    bash: [
      "set -euo pipefail",
      `for file in src/feature${seed}/*.ts; do`,
      '  echo "checking $file"',
      '  node --check "$file"',
      "done",
    ],
  };
  return ["```" + lang, ...body[lang]!, "```"].join("\n");
}

/**
 * A long markdown reply: headings, paragraphs, nested lists, tables, code blocks, quotes and
 * inline code, repeated in sections until it is at least `targetBytes` long.
 */
export function longMarkdown(targetBytes = 20_000): string {
  const sections: string[] = [
    "# Refactor report\n\nHere is the full write-up of the change, section by section.",
  ];
  let size = sections[0]!.length;
  for (let section = 1; size < targetBytes; section++) {
    const parts = [
      `## ${section}. ${words(4, section)}`,
      `${words(45, section)}. See \`packages/module${section}/index.ts\` and **${words(3, section + 1)}** for context.`,
      [
        `1. ${words(8, section + 2)}`,
        `2. ${words(9, section + 3)}`,
        `   - ${words(6, section + 4)}`,
        `   - ${words(7, section + 5)} with \`flag${section}\``,
        `3. ${words(8, section + 6)}`,
      ].join("\n"),
      codeBlock(section),
      section % 2 === 0 ? table(section) : `> ${words(20, section + 7)}.`,
      `${words(35, section + 8)}.`,
    ];
    const text = parts.join("\n\n");
    sections.push(text);
    size += text.length + 2;
  }
  return sections.join("\n\n");
}
