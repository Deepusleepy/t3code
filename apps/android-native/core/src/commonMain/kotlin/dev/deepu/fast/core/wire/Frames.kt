package dev.deepu.fast.core.wire

internal object FrameKeys : KeyTable() {
  val tag = key("_tag")
  val requestId = key("requestId")
  val values = key("values")
  val exit = key("exit")
  val defect = key("defect")
}

internal object FrameTags : KeyTable() {
  val chunk = key("Chunk")
  val exit = key("Exit")
  val defect = key("Defect")
  val ping = key("Ping")
  val pong = key("Pong")
  val eof = key("Eof")
}

/** Receives each server frame as bounds into the frame text, so no payload is parsed to route it. */
interface FrameSink {
  /** `text[start, end)` is the chunk's `values` array. */
  fun chunk(requestId: String, text: String, start: Int, end: Int)

  /** `text[start, end)` is the raw `exit` value. */
  fun exit(requestId: String, text: String, start: Int, end: Int)

  /** `text[start, end)` is the raw `defect` value, or empty when the frame carried none. */
  fun defect(text: String, start: Int, end: Int)

  fun ping()

  fun pong()

  fun eof()

  fun unknown()
}

/**
 * Splits one socket text into frames by tag and request id. A frame is routed after one skip over
 * its bytes, so Pong and Exit are never parsed behind a large chunk in the same text.
 */
class FrameSlicer {
  private val reader = JsonReader()
  private val pool = StringPool(64)
  private val members = IntArray(FrameKeys.read.size)
  private val ends = IntArray(FrameKeys.read.size)

  fun slice(text: String, sink: FrameSink) {
    val r = reader
    r.reset(text)
    try {
      if (r.isArray()) {
        r.beginArray()
        while (r.nextElement()) frame(sink)
      } else frame(sink)
      r.expectEnd()
    } finally {
      r.release()
    }
  }

  private fun frame(sink: FrameSink) {
    val r = reader
    r.indexMembers(FrameKeys, members, ends)
    val resume = r.pos
    val tag = if (seek(FrameKeys.tag) && r.isString()) r.readToken(FrameTags) else JsonReader.UNKNOWN
    when (tag) {
      FrameTags.chunk -> {
        val requestId = requestId()
        if (!seek(FrameKeys.values) || !r.isArray()) throw WireFault("chunk without values")
        sink.chunk(requestId, r.text, r.pos, ends[FrameKeys.values])
      }
      FrameTags.exit -> {
        val requestId = requestId()
        if (!seek(FrameKeys.exit)) throw WireFault("exit without body")
        sink.exit(requestId, r.text, r.pos, ends[FrameKeys.exit])
      }
      FrameTags.defect -> if (seek(FrameKeys.defect)) sink.defect(r.text, r.pos, ends[FrameKeys.defect]) else sink.defect(r.text, 0, 0)
      FrameTags.ping -> sink.ping()
      FrameTags.pong -> sink.pong()
      FrameTags.eof -> sink.eof()
      else -> sink.unknown()
    }
    r.pos = resume
  }

  private fun seek(key: Int): Boolean {
    val offset = members[key]
    if (offset == ABSENT) return false
    reader.pos = offset
    return true
  }

  private fun requestId(): String {
    val r = reader
    if (!seek(FrameKeys.requestId)) throw WireFault("frame without requestId")
    if (r.isString()) return r.readPooled(pool)
    return r.text.substring(r.pos, ends[FrameKeys.requestId])
  }
}

/** Finds start and end bounds of each known member of the object at the reader in a single pass. */
internal fun JsonReader.indexMembers(keys: KeyTable, offsets: IntArray, ends: IntArray) {
  offsets.fill(ABSENT)
  beginObject()
  while (true) {
    val key = nextKey(keys)
    if (key == JsonReader.END) return
    if (key >= 0) {
      peek()
      offsets[key] = pos
      skipValue()
      ends[key] = pos
    } else skipValue()
  }
}
