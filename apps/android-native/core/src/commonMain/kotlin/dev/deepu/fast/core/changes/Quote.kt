package dev.deepu.fast.core.changes

import dev.deepu.fast.core.files.MAX_QUOTE_CHARS
import dev.deepu.fast.core.files.fencedQuote

fun Patch.quote(repo: Repository, hunk: Hunk, side: Side, range: IntRange, scope: ChangeScope, comment: String): String? {
  if (omission != null || range.isEmpty() || range.last - range.first >= MAX_QUOTE_CHARS || hunks.none { it === hunk }) return null
  val code = StringBuilder()
  var number = range.first
  for (line in hunk.lines) {
    val at = line.number(side) ?: continue
    if (at !in range) continue
    if (at != number) return null
    if (number++ != range.first) code.append('\n')
    code.append(source.text, source.start(line.index), source.end(line.index))
    if (code.length > MAX_QUOTE_CHARS) return null
  }
  if (number - 1 != range.last) return null
  val name = if (side == Side.Old) previous ?: path else path
  val relative = if (repo.relative.isBlank()) name else "${repo.relative}/$name"
  val quote = fencedQuote(relative.replace("\n", "\\n").replace("\r", "\\r"), code.toString(), range.first, range.last) ?: return null
  val revision = repo.revision
  val origin = when (scope) {
    is ChangeScope.Turn -> "Turn ${scope.number} · ${revision.head ?: revision.hash}"
    ChangeScope.Uncommitted -> "Uncommitted · ${revision.hash}"
    ChangeScope.Branch -> "Branch · ${listOfNotNull(revision.base, revision.mergeBase, revision.head, revision.hash).joinToString(" · ")}"
  }
  val note = listOfNotNull(origin, side.name, index, if (deleted) "Deleted" else previous?.let { "$it → $path" }).joinToString(" · ")
  return (note.replace('\n', ' ').replace('\r', ' ') + "\n" + quote + if (comment.isBlank()) "" else "\n\n$comment").takeIf { it.length <= MAX_QUOTE_CHARS }
}
