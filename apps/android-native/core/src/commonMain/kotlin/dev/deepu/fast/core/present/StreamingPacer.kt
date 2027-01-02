package dev.deepu.fast.core.present

class StreamingPacer {
  private var source = ""
  private var streaming = false
  private var smooth = true
  private var revealed = 0
  private var wordsEnd = 0
  private var wordEnds = IntArray(32)
  private var wordDue = DoubleArray(32)
  private var head = 0
  private var count = 0
  private var emaGapSec = 0.0
  private var lastArrivalSec = Double.NaN
  private var tailHoldSinceSec = Double.NaN
  private var finishing = false

  val currentRevealed: Int
    get() = revealed

  val targetLength: Int
    get() = source.length

  fun reset(length: Int = 0) {
    val clamped = length.coerceAtLeast(0)
    source = ""
    streaming = false
    revealed = clamped
    wordsEnd = clamped
    head = 0
    count = 0
    emaGapSec = 0.0
    lastArrivalSec = Double.NaN
    tailHoldSinceSec = Double.NaN
    finishing = false
  }

  fun update(text: String, streaming: Boolean, smooth: Boolean, nowSec: Double): Boolean {
    val prevRevealed = revealed
    val prevLength = source.length
    val wasStreaming = this.streaming
    this.streaming = streaming
    this.smooth = smooth
    source = text

    if (!smooth) {
      revealed = text.length
      wordsEnd = text.length
      head = 0
      count = 0
      tailHoldSinceSec = Double.NaN
      finishing = false
      return revealed != prevRevealed
    }

    if (text.length < revealed) {
      revealed = text.length
      wordsEnd = text.length
      head = 0
      count = 0
      tailHoldSinceSec = Double.NaN
      finishing = false
      return revealed != prevRevealed
    }

    if (wordsEnd > text.length) {
      dropAfter(text.length)
      wordsEnd = if (count > 0) wordEnds[(head + count - 1) % wordEnds.size] else revealed
    }

    if (text.length > prevLength) {
      if (!lastArrivalSec.isNaN()) {
        val dt = (nowSec - lastArrivalSec).coerceIn(0.0, MAX_SPREAD_SEC)
        emaGapSec = if (emaGapSec == 0.0) dt else EMA_PREV_WEIGHT * emaGapSec + EMA_NEW_WEIGHT * dt
      }
      lastArrivalSec = nowSec
    }

    stepQueue(nowSec)

    if (!streaming) {
      tailHoldSinceSec = Double.NaN
      if (wordsEnd < text.length) {
        enqueueWords(text, wordsEnd, text.length, nowSec, DRAIN_SEC, holdTail = false)
      }
      if (wasStreaming && count > 0) {
        rescheduleQueue(nowSec, DRAIN_SEC)
      }
      finishing = revealed < text.length
      stepQueue(nowSec)
      if (revealed >= text.length) finishing = false
      return revealed != prevRevealed
    }

    finishing = false
    val spread = if (emaGapSec == 0.0) FIRST_SPREAD_SEC else emaGapSec.coerceIn(FIRST_SPREAD_SEC, MAX_SPREAD_SEC)
    if (wordsEnd < text.length) {
      val beforeWordsEnd = wordsEnd
      enqueueWords(text, wordsEnd, text.length, nowSec, spread, holdTail = true)
      if (wordsEnd > beforeWordsEnd) {
        tailHoldSinceSec = if (wordsEnd < text.length) nowSec else Double.NaN
      } else if (wordsEnd < text.length) {
        if (tailHoldSinceSec.isNaN()) tailHoldSinceSec = nowSec
        val overdue = nowSec - tailHoldSinceSec >= TAIL_HOLD_SEC
        val tooLong = text.length - wordsEnd >= MAX_TAIL_HOLD_CHARS
        if (overdue || tooLong) {
          val releaseEnd = safeSurrogateEnd(text, text.length)
          if (releaseEnd > wordsEnd) {
            enqueueWords(text, wordsEnd, releaseEnd, nowSec, spread, holdTail = false)
            tailHoldSinceSec = if (wordsEnd < text.length) nowSec else Double.NaN
          }
        }
      } else {
        tailHoldSinceSec = Double.NaN
      }
      if (wordsEnd > beforeWordsEnd && count > 1) {
        val span = spread.coerceAtMost(MAX_LAG_SEC)
        rescheduleQueue(nowSec, span)
      }
    } else {
      tailHoldSinceSec = Double.NaN
    }

    stepQueue(nowSec)
    return revealed != prevRevealed
  }

  fun step(nowSec: Double): Boolean {
    val prevRevealed = revealed
    if (!smooth) {
      if (revealed != source.length) {
        revealed = source.length
        wordsEnd = source.length
        head = 0
        count = 0
        finishing = false
      }
      return revealed != prevRevealed
    }

    if (streaming && wordsEnd < source.length && !tailHoldSinceSec.isNaN() && nowSec - tailHoldSinceSec >= TAIL_HOLD_SEC) {
      val releaseEnd = safeSurrogateEnd(source, source.length)
      if (releaseEnd > wordsEnd) {
        enqueueWords(source, wordsEnd, releaseEnd, nowSec, 0.0, holdTail = false)
      }
      tailHoldSinceSec = if (wordsEnd < source.length) nowSec else Double.NaN
    }

    stepQueue(nowSec)
    if (!streaming && revealed >= source.length) finishing = false
    return revealed != prevRevealed
  }

  fun revealedLength(nowSec: Double): Int {
    step(nowSec)
    return revealed
  }

  fun revealedSlice(nowSec: Double): String {
    val len = revealedLength(nowSec)
    return if (len >= source.length) source else source.substring(0, len)
  }

  fun isWaiting(nowSec: Double): Boolean {
    step(nowSec)
    if (!smooth) return false
    return revealed < source.length && (count > 0 || !tailHoldSinceSec.isNaN() || finishing)
  }

  fun isDrained(nowSec: Double): Boolean {
    step(nowSec)
    return !streaming && revealed >= source.length
  }

  fun isStalled(nowSec: Double, stallSec: Double = STALL_SEC): Boolean {
    step(nowSec)
    return streaming && revealed >= source.length && !lastArrivalSec.isNaN() && nowSec - lastArrivalSec >= stallSec
  }

  private fun stepQueue(nowSec: Double) {
    while (count > 0) {
      val due = wordDue[head]
      if (due > nowSec) break
      val end = wordEnds[head]
      head = (head + 1) % wordEnds.size
      count--
      if (end > revealed) revealed = end.coerceAtMost(source.length)
    }
  }

  private fun dropAfter(limit: Int) {
    while (count > 0) {
      val lastIdx = (head + count - 1) % wordEnds.size
      if (wordEnds[lastIdx] <= limit) break
      count--
    }
  }

  private fun enqueueWords(text: String, from: Int, to: Int, nowSec: Double, spreadSec: Double, holdTail: Boolean) {
    val safeEnd = if (holdTail) safePrefixEnd(text, from, to) else to
    if (safeEnd <= from) return

    var added = 0
    var pos = from
    while (pos < safeEnd) {
      var next = pos
      while (next < safeEnd && !text[next].isWhitespace()) next++
      while (next < safeEnd && text[next].isWhitespace()) {
        val ch = text[next]
        next++
        if (ch == '\n') break
      }
      if (next == pos) next = safeEnd
      push(next, nowSec)
      added++
      pos = next
    }
    wordsEnd = safeEnd

    if (added > 0) {
      val span = spreadSec.coerceAtMost(MAX_LAG_SEC)
      val base = count - added
      for (i in 0 until added) {
        val idx = (head + base + i) % wordEnds.size
        wordDue[idx] = nowSec + span * (i + 1) / added
      }
    }
  }

  private fun rescheduleQueue(nowSec: Double, spanSec: Double) {
    if (count <= 0) return
    val span = spanSec.coerceIn(0.0, MAX_LAG_SEC)
    val total = count
    for (i in 0 until total) {
      val idx = (head + i) % wordEnds.size
      wordDue[idx] = nowSec + span * (i + 1) / total
    }
  }

  private fun push(end: Int, dueSec: Double) {
    if (count == wordEnds.size) grow()
    val tailIdx = (head + count) % wordEnds.size
    wordEnds[tailIdx] = end
    wordDue[tailIdx] = dueSec
    count++
  }

  private fun grow() {
    val oldCap = wordEnds.size
    val newCap = oldCap * 2
    val nextEnds = IntArray(newCap)
    val nextDue = DoubleArray(newCap)
    for (i in 0 until count) {
      val src = (head + i) % oldCap
      nextEnds[i] = wordEnds[src]
      nextDue[i] = wordDue[src]
    }
    wordEnds = nextEnds
    wordDue = nextDue
    head = 0
  }

  private fun safePrefixEnd(text: String, from: Int, to: Int): Int {
    if (to <= from) return from
    var end = to
    val lastBreak = text.lastIndexOf('\n', end - 1)
    val lineStart = if (lastBreak < 0) 0 else lastBreak + 1
    if (lineStart < end && isIncompleteLineConstruct(text, lineStart, end)) {
      end = lineStart
    }
    if (end <= from) return from

    if (!text[end - 1].isWhitespace()) {
      var back = end
      while (back > from && !text[back - 1].isWhitespace()) back--
      end = back
    }
    if (end <= from) return from

    val afterLineStart = text.lastIndexOf('\n', end - 1).let { if (it < 0) 0 else it + 1 }
    if (afterLineStart < end && isLineOpenerOnly(text, afterLineStart, end)) {
      end = afterLineStart
    }
    if (end <= from) return from

    while (end > from) {
      val tokenStart = previousTokenStart(text, from, end)
      if (isTrailingSyntaxOpener(text, tokenStart, end)) {
        end = tokenStart
      } else {
        break
      }
    }
    return end.coerceAtLeast(from)
  }

  private fun isIncompleteLineConstruct(text: String, start: Int, end: Int): Boolean {
    var i = start
    while (i < end && i - start < 3 && text[i] == ' ') i++
    if (i >= end) return false
    val ch = text[i]
    if (ch == '|') return true
    if (ch == '`' || ch == '~') {
      var run = i
      while (run < end && text[run] == ch) run++
      if (run - i >= 3) return true
    }
    return isLineOpenerOnly(text, start, end)
  }

  private fun isLineOpenerOnly(text: String, start: Int, end: Int): Boolean {
    var i = start
    while (i < end && i - start < 3 && text[i] == ' ') i++
    if (i >= end) return false
    return when (val ch = text[i]) {
      '#' -> {
        var j = i
        while (j < end && text[j] == '#') j++
        val hashes = j - i
        if (hashes !in 1..6) return false
        while (j < end && text[j] == ' ') j++
        j == end
      }
      '-', '+', '*' -> {
        var j = i + 1
        while (j < end && (text[j] == ch || text[j] == ' ')) j++
        j == end
      }
      '>' -> {
        var j = i + 1
        while (j < end && (text[j] == '>' || text[j] == ' ')) j++
        j == end
      }
      in '0'..'9' -> {
        var j = i
        while (j < end && text[j] in '0'..'9') j++
        if (j == end) return true
        if (text[j] != '.' && text[j] != ')') return false
        j++
        while (j < end && text[j] == ' ') j++
        j == end
      }
      else -> false
    }
  }

  private fun previousTokenStart(text: String, floor: Int, end: Int): Int {
    var i = end
    while (i > floor && text[i - 1].isWhitespace()) i--
    while (i > floor && !text[i - 1].isWhitespace()) i--
    return i
  }

  private fun isTrailingSyntaxOpener(text: String, start: Int, end: Int): Boolean {
    var trimmedEnd = end
    while (trimmedEnd > start && text[trimmedEnd - 1].isWhitespace()) trimmedEnd--
    if (trimmedEnd <= start) return false
    val len = trimmedEnd - start
    if (len > 3) return false
    val first = text[start]
    if (first == '[' || first == '!') return len == 1 || (len == 2 && first == '!' && text[start + 1] == '[')
    if (first != '*' && first != '_' && first != '`' && first != '~') return false
    for (i in start until trimmedEnd) if (text[i] != first) return false
    return true
  }

  private fun safeSurrogateEnd(text: String, end: Int): Int {
    val clamped = end.coerceIn(0, text.length)
    return if (clamped > 0 && text[clamped - 1].isHighSurrogate()) clamped - 1 else clamped
  }

  companion object {
    const val MAX_SPREAD_SEC = 1.0
    const val MAX_LAG_SEC = 1.0
    const val TAIL_HOLD_SEC = 0.5
    const val MAX_TAIL_HOLD_CHARS = 24
    const val DRAIN_SEC = 0.2
    const val FIRST_SPREAD_SEC = 0.05
    const val REVEAL_INTERVAL_MS = 25L
    const val STALL_SEC = 0.6
    private const val EMA_PREV_WEIGHT = 0.7
    private const val EMA_NEW_WEIGHT = 0.3
  }
}
