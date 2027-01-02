package dev.deepu.fast.app.changes

import dev.deepu.fast.core.changes.Hunk
import dev.deepu.fast.core.changes.Patch
import dev.deepu.fast.core.changes.PatchLine
import dev.deepu.fast.core.files.SourceText

private const val MAX_TOKENS = 128

private class DiffScratch {
  val aStarts = IntArray(MAX_TOKENS)
  val aEnds = IntArray(MAX_TOKENS)
  val bStarts = IntArray(MAX_TOKENS)
  val bEnds = IntArray(MAX_TOKENS)
  var dp = IntArray(0)

  fun dpOf(size: Int): IntArray {
    if (dp.size < size) dp = IntArray(size)
    return dp
  }
}

private fun isWordChar(c: Char): Boolean = c == '_' || c.isLetterOrDigit()

private fun scanTokens(text: String, lineStart: Int, lineEnd: Int, starts: IntArray, ends: IntArray): Int {
  var count = 0
  var p = lineStart
  while (p < lineEnd) {
    val c = text[p]
    if (c.isWhitespace()) {
      p++
      continue
    }
    if (count >= MAX_TOKENS) return MAX_TOKENS + 1
    starts[count] = p
    if (isWordChar(c)) {
      p++
      while (p < lineEnd && isWordChar(text[p])) p++
    } else {
      p++
    }
    ends[count] = p
    count++
  }
  return count
}

private fun sameToken(text: String, s1: Int, e1: Int, s2: Int, e2: Int): Boolean {
  val len = e1 - s1
  return len == e2 - s2 && text.regionMatches(s1, text, s2, len)
}

private fun diffPair(
  source: SourceText,
  lineA: Int,
  lineB: Int,
  scratch: DiffScratch,
  out: MutableMap<Int, List<IntRange>>,
  wantB: Boolean,
) {
  val text = source.text
  val aCount = scanTokens(text, source.start(lineA), source.end(lineA), scratch.aStarts, scratch.aEnds)
  if (aCount > MAX_TOKENS) return
  val bCount = scanTokens(text, source.start(lineB), source.end(lineB), scratch.bStarts, scratch.bEnds)
  if (bCount > MAX_TOKENS) return
  val aStarts = scratch.aStarts
  val aEnds = scratch.aEnds
  val bStarts = scratch.bStarts
  val bEnds = scratch.bEnds
  var prefix = 0
  val minLen = minOf(aCount, bCount)
  while (prefix < minLen && sameToken(text, aStarts[prefix], aEnds[prefix], bStarts[prefix], bEnds[prefix])) prefix++
  var aTail = aCount
  var bTail = bCount
  while (aTail > prefix && bTail > prefix && sameToken(text, aStarts[aTail - 1], aEnds[aTail - 1], bStarts[bTail - 1], bEnds[bTail - 1])) {
    aTail--
    bTail--
  }
  val m = aTail - prefix
  val n = bTail - prefix
  if (m == 0 && n == 0) return
  if (m == 0 || n == 0) {
    if (m > 0) {
      val listA = ArrayList<IntRange>(m)
      for (i in prefix until aTail) {
        listA.add(source.cellOf(lineA, aStarts[i]) until source.cellOf(lineA, aEnds[i]))
      }
      out[lineA] = listA
    }
    if (wantB && n > 0) {
      val listB = ArrayList<IntRange>(n)
      for (j in prefix until bTail) {
        listB.add(source.cellOf(lineB, bStarts[j]) until source.cellOf(lineB, bEnds[j]))
      }
      out[lineB] = listB
    }
    return
  }
  val stride = n + 1
  val dp = scratch.dpOf((m + 1) * stride)
  dp.fill(0, m * stride, (m + 1) * stride)
  for (i in m - 1 downTo 0) {
    val rowOff = i * stride
    val nextOff = rowOff + stride
    dp[rowOff + n] = 0
    val as1 = aStarts[prefix + i]
    val ae1 = aEnds[prefix + i]
    for (j in n - 1 downTo 0) {
      dp[rowOff + j] = if (sameToken(text, as1, ae1, bStarts[prefix + j], bEnds[prefix + j])) {
        1 + dp[nextOff + j + 1]
      } else {
        maxOf(dp[nextOff + j], dp[rowOff + j + 1])
      }
    }
  }
  var listA: ArrayList<IntRange>? = null
  var j = 0
  for (i in 0 until m) {
    val as1 = aStarts[prefix + i]
    val ae1 = aEnds[prefix + i]
    while (j < n && !sameToken(text, as1, ae1, bStarts[prefix + j], bEnds[prefix + j]) && dp[i * stride + j + 1] > dp[(i + 1) * stride + j]) j++
    if (j < n && sameToken(text, as1, ae1, bStarts[prefix + j], bEnds[prefix + j])) {
      j++
    } else {
      val target = listA ?: ArrayList<IntRange>().also { listA = it }
      target.add(source.cellOf(lineA, as1) until source.cellOf(lineA, ae1))
    }
  }
  listA?.let { out[lineA] = it }
  if (!wantB) return
  var listB: ArrayList<IntRange>? = null
  var i = 0
  for (bj in 0 until n) {
    val bs1 = bStarts[prefix + bj]
    val be1 = bEnds[prefix + bj]
    while (i < m && !sameToken(text, aStarts[prefix + i], aEnds[prefix + i], bs1, be1) && dp[(i + 1) * stride + bj] > dp[i * stride + bj + 1]) i++
    if (i < m && sameToken(text, aStarts[prefix + i], aEnds[prefix + i], bs1, be1)) {
      i++
    } else {
      val target = listB ?: ArrayList<IntRange>().also { listB = it }
      target.add(source.cellOf(lineB, bs1) until source.cellOf(lineB, be1))
    }
  }
  listB?.let { out[lineB] = it }
}

internal fun computeWordDiffs(patch: Patch): Map<Int, List<IntRange>> {
  val source = patch.source
  val scratch = DiffScratch()
  val out = HashMap<Int, List<IntRange>>()
  for (hunk in patch.hunks) {
    val lines = hunk.lines
    var pos = 0
    while (pos < lines.size) {
      val line = lines[pos]
      if (line.old != null && line.new != null) {
        pos++
        continue
      }
      val start = pos
      var split = start
      while (split < lines.size && lines[split].new == null) split++
      var end = split
      while (end < lines.size && lines[end].old == null) end++
      val removed = split - start
      val added = end - split
      if (removed in 1..MAX_TOKENS && added > 0) {
        val pairs = minOf(removed, added, MAX_TOKENS)
        for (k in 0 until pairs) {
          diffPair(source, lines[start + k].index, lines[split + k].index, scratch, out, wantB = true)
        }
      }
      pos = if (end > start) end else start + 1
    }
  }
  return out
}

internal fun changedWords(patch: Patch, hunk: Hunk, line: PatchLine): List<IntRange> {
  if (line.old != null && line.new != null) return emptyList()
  val lines = hunk.lines
  val position = line.index - lines.first().index
  var start = position
  while (start > 0 && position - start < MAX_TOKENS) {
    val previous = lines[start - 1]
    if (previous.new != null && previous.old != null) break
    start--
  }
  var split = start
  while (split < lines.size && split - start < MAX_TOKENS && lines[split].new == null) split++
  val other = if (line.new == null) split + position - start else start + position - split
  val peer = lines.getOrNull(other)?.takeIf {
    if (line.new == null) (split..other).all { index -> lines[index].old == null } else other in start until split && it.new == null
  } ?: return emptyList()
  val out = HashMap<Int, List<IntRange>>(2)
  diffPair(patch.source, line.index, peer.index, DiffScratch(), out, wantB = false)
  return out[line.index].orEmpty()
}
