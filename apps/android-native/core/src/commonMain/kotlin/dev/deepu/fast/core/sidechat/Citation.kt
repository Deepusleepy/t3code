package dev.deepu.fast.core.sidechat

import dev.deepu.fast.core.MessageId
import dev.deepu.fast.core.ThreadRef
import dev.deepu.fast.core.wire.JsonWriter.quote

data class AssistantMessage(val thread: ThreadRef, val id: MessageId, val text: String) {
  fun cite(from: Int, until: Int, comment: String? = null): Citation {
    require(from >= 0 && until in (from + 1)..text.length && until - from <= 8000)
    require(!text.splitsPair(from) && !text.splitsPair(until))
    val passage = text.substring(from, until)
    val normalized = text.foldSpaces()
    val start = text.substring(0, from).foldSpaces().length -
      if (from > 0 && text[from - 1].space() && text[from].space()) 1 else 0
    val end = text.substring(0, until).foldSpaces().length
    var left = (start - 32).coerceAtLeast(0)
    var right = (end + 32).coerceAtMost(normalized.length)
    if (normalized.splitsPair(left)) left++
    if (normalized.splitsPair(right)) right--
    return Citation(
      thread, id, passage, start, end, normalized.substring(left, start), normalized.substring(end, right),
      comment?.trim()?.takeIf { it.isNotEmpty() },
    )
  }
}

data class CitationJump(val messageIndex: Int, val highlight: IntRange?)

data class Citation(
  val thread: ThreadRef,
  val messageId: MessageId,
  val text: String,
  val start: Int,
  val end: Int,
  val prefix: String,
  val suffix: String,
  val comment: String? = null,
) {
  init {
    for (id in listOf(thread.environmentId.value, thread.threadId.value, messageId.value)) {
      require(id.length in 1..4096 && id.trim() == id)
    }
    require(start >= 0 && end > start && text.isNotBlank() && text.length <= 8000)
    require(prefix.length <= 32 && suffix.length <= 32 && (comment?.length ?: 0) <= 8000)
  }

  fun payload(): String = buildString {
    append("""{"version":1,"environmentId":${quote(thread.environmentId.value)},"threadId":${quote(thread.threadId.value)}""")
    append(""","messageId":${quote(messageId.value)},"text":${quote(text)},"start":$start,"end":$end""")
    append(""","prefix":${quote(prefix)},"suffix":${quote(suffix)}""")
    if (comment != null) append(""","comment":${quote(comment)}""")
    append('}')
  }

  fun markdown(): String = buildString {
    append("[Assistant quote](t3-citation://v1/")
    append(thread.environmentId.value.escaped()).append('/').append(thread.threadId.value.escaped())
    append('/').append(messageId.value.escaped())
    append("?text=").append(text.escaped(form = true)).append("&start=$start&end=$end")
    append("&prefix=").append(prefix.escaped(form = true)).append("&suffix=").append(suffix.escaped(form = true))
    if (comment != null) append("&comment=").append(comment.escaped(form = true))
    append(')')
  }

  fun resolve(messages: List<AssistantMessage>): CitationJump? {
    val index = messages.indexOfFirst { it.thread == thread && it.id == messageId }
    if (index < 0) return null
    val source = messages[index].text
    val offsets = IntArray(source.length + 1)
    val normalized = source.foldSpaces(offsets)
    val passage = text.foldSpaces()
    val before = prefix.foldSpaces()
    val after = suffix.foldSpaces()
    var match: IntRange? = null
    var only: IntRange? = null
    var count = 0
    var position = normalized.indexOf(passage)
    while (position >= 0) {
      val limit = position + passage.length
      only = offsets[position] until offsets[limit]
      count++
      if (normalized.startsWith(before, position - before.length) && normalized.startsWith(after, limit)) {
        if (match != null) return CitationJump(index, null)
        match = only
      }
      position = normalized.indexOf(passage, position + 1)
    }
    return CitationJump(index, match ?: only.takeIf { count == 1 })
  }
}

private fun String.splitsPair(at: Int) =
  at in 1 until length && this[at - 1].isHighSurrogate() && this[at].isLowSurrogate()

private fun Char.space() = isWhitespace() || this == '\uFEFF'

private fun String.foldSpaces(offsets: IntArray? = null): String = buildString {
  var space = false
  for ((index, c) in this@foldSpaces.withIndex()) {
    val next = c.space()
    if (!space || !next) {
      offsets?.set(length, index)
      append(if (next) ' ' else c)
    }
    space = next
  }
  offsets?.set(length, this@foldSpaces.length)
}

private fun String.escaped(form: Boolean = false): String = buildString {
  for (byte in this@escaped.encodeToByteArray()) {
    val code = byte.toInt() and 255
    val c = code.toChar()
    when {
      c in '0'..'9' || c in 'A'..'Z' || c in 'a'..'z' || c in "-._" || c == (if (form) '*' else '~') -> append(c)
      form && c == ' ' -> append('+')
      else -> append('%').append("0123456789ABCDEF"[code shr 4]).append("0123456789ABCDEF"[code and 15])
    }
  }
}
