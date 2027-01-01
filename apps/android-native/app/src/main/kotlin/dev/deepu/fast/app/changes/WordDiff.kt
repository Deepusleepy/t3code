package dev.deepu.fast.app.changes

import dev.deepu.fast.core.changes.Hunk
import dev.deepu.fast.core.changes.Patch
import dev.deepu.fast.core.changes.PatchLine

private val word = Regex("""[\p{L}\p{N}_]+|[^\s]""")

internal fun changedWords(patch: Patch, hunk: Hunk, line: PatchLine): List<IntRange> {
  if (line.old != null && line.new != null) return emptyList()
  val lines = hunk.lines
  val position = line.index - lines.first().index
  var start = position
  while (start > 0 && position - start < 128) {
    val previous = lines[start - 1]
    if (previous.new != null && previous.old != null) break
    start--
  }
  var split = start
  while (split < lines.size && split - start < 128 && lines[split].new == null) split++
  val other = if (line.new == null) split + position - start else start + position - split
  val peer = lines.getOrNull(other)?.takeIf {
    if (line.new == null) (split..other).all { index -> lines[index].old == null } else other in start until split && it.new == null
  } ?: return emptyList()
  val source = patch.source
  fun tokens(index: Int) = word.findAll(source.lines(index, index)).take(129).map { it.value to it.range }.toList()
  val a = tokens(line.index)
  val b = tokens(peer.index)
  if (a.size > 128 || b.size > 128) return emptyList()
  val lengths = Array(a.size + 1) { IntArray(b.size + 1) }
  for (i in a.indices.reversed()) for (j in b.indices.reversed()) {
    lengths[i][j] = if (a[i].first == b[j].first) 1 + lengths[i + 1][j + 1]
      else maxOf(lengths[i + 1][j], lengths[i][j + 1])
  }
  return buildList {
    var j = 0
    for (i in a.indices) {
      while (j < b.size && a[i].first != b[j].first && lengths[i][j + 1] > lengths[i + 1][j]) j++
      if (j < b.size && a[i].first == b[j].first) j++
      else {
        val offset = source.start(line.index)
        val range = a[i].second
        add(source.cellOf(line.index, offset + range.first) until source.cellOf(line.index, offset + range.last + 1))
      }
    }
  }
}
