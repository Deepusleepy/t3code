package dev.deepu.fast.core.fakehost

import java.util.Base64

/** A project worth browsing in both of the fake host's workspaces: nested folders, ignored ones, one 20,000 line file, one long minified line, an image and a binary. */
fun FakeFiles.writeDemo() {
  for (root in listOf("/work/project-app", "/work/project-site")) {
    write("$root/README.md", "# Demo project\n\nA small project the fake host keeps for trying the file screens.\n\n- `src/feed/FeedList.tsx` draws the feed\n- `src/generated/schema.ts` is long on purpose\n")
    write("$root/package.json", "{\n  \"name\": \"demo\",\n  \"private\": true,\n  \"scripts\": {\n    \"build\": \"vite build\"\n  }\n}\n")
    write("$root/.gitignore", "node_modules\ndist\n")
    write("$root/src/feed/FeedList.tsx", FEED_LIST)
    for (n in 1..12) write("$root/src/feed/row$n.ts", "/** Row $n. */\nexport const height$n = ${n * 8};\n")
    write("$root/src/generated/schema.ts", longSource(20_000))
    write("$root/src/i18n/ja.json", "{\n  \"open\": \"ファイルを開く\",\n  \"done\": \"完了 ✅\"\n}\n")
    write("$root/dist/app.min.js", "var a=" + (1..4_000).joinToString(",") { "{id:$it,name:\"item$it\"}" } + ";")
    write("$root/assets/gradient.png", Base64.getDecoder().decode(GRADIENT))
    write("$root/assets/data.bin", ByteArray(2_048) { (it % 7).toByte() })
    write("$root/node_modules/left-pad/index.js", "module.exports = (s, n) => String(s).padStart(n);\n")
    ignore("$root/node_modules")
    ignore("$root/dist")
  }
}

/** [lines] lines of plausible TypeScript with comments, strings, numbers and calls in it. */
fun longSource(lines: Int): String = buildString(lines * 40) {
  for (n in 1..lines) {
    when (n % 8) {
      1 -> append("/** Field $n of the generated schema. */")
      2 -> append("export interface Field$n extends Base {")
      3 -> append("  readonly id: string; // \"f$n\"")
      4 -> append("  readonly size: number;")
      5 -> append("}")
      6 -> append("export const field$n = defineField(\"field-$n\", { size: $n, tags: ['a', 'b'] });")
      7 -> append("if (field$n.size > ${n * 3}) throw new RangeError(`too big: \${field$n.size}`);")
      else -> Unit
    }
    append('\n')
  }
}

private const val FEED_LIST =
  "import { memo } from \"react\";\n\nimport { height1 } from \"./row1\";\n\nexport interface FeedListProps {\n  readonly rows: ReadonlyArray<string>;\n}\n\n" +
    "// Rows keep their height, so the list never measures them.\nexport const FeedList = memo(function FeedList({ rows }: FeedListProps) {\n" +
    "  return (\n    <ul style={{ lineHeight: height1 }}>\n      {rows.map((row) => (\n        <li key={row}>{row}</li>\n      ))}\n    </ul>\n  );\n});\n"

private const val GRADIENT =
  "iVBORw0KGgoAAAANSUhEUgAAAAwAAAAICAIAAABChommAAAAs0lEQVR42g3KMREAIQwAwUigoaemwkGQQBEBtOlQkEECMxg4CUj833pFhCQUoQldGMIUlrCFIyA8QSSTMiXTMj0zMjOzMjtzMmRe/lMlVUqlVXplVGZlVXblVKi8+iclKUVpSleGMpWlbOUoKE//ZCSjGM3oxjCmsYxtHAPj2Z+c5BSnOd0ZznSWs53j4Dz/U5CCErSgByOYwQp2cAKCF3+6pEu5tEu/jMu8rMu+nAuXd/kAzNJ4kQuJHIsAAAAASUVORK5CYII="
