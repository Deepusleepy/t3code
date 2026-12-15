package dev.deepu.fast.core.testing

import dev.deepu.fast.core.domain.ShellStreamValue
import dev.deepu.fast.core.domain.ThreadStreamValue
import dev.deepu.fast.core.wire.FrameSink
import dev.deepu.fast.core.wire.FrameSlicer
import dev.deepu.fast.core.wire.JsonReader
import dev.deepu.fast.core.wire.ShellStreamCodec
import dev.deepu.fast.core.wire.ThreadStreamCodec
import dev.deepu.fast.core.wire.forEachValue
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/** What a socket text held, in arrival order. */
class RecordingSink : FrameSink {
  val frames = ArrayList<String>()

  override fun chunk(requestId: String, text: String, start: Int, end: Int) {
    frames.add("chunk $requestId ${text.substring(start, end)}")
  }

  override fun exit(requestId: String, text: String, start: Int, end: Int) {
    frames.add("exit $requestId ${text.substring(start, end)}")
  }

  override fun defect(text: String, start: Int, end: Int) {
    frames.add("defect ${text.substring(start, end)}")
  }

  override fun ping() {
    frames.add("ping")
  }

  override fun pong() {
    frames.add("pong")
  }

  override fun eof() {
    frames.add("eof")
  }

  override fun unknown() {
    frames.add("unknown")
  }
}

/** Decodes every value of every chunk in [frame] in place, the way the router hands them to a subscription. */
fun <T> chunkValues(frame: String, decode: (String, Int, Int) -> T): List<T> {
  val values = ArrayList<T>()
  val reader = JsonReader()
  FrameSlicer().slice(
    frame,
    object : FrameSink {
      override fun chunk(requestId: String, text: String, start: Int, end: Int) {
        forEachValue(text, start, end, reader) { from, to -> values.add(decode(text, from, to)) }
      }

      override fun exit(requestId: String, text: String, start: Int, end: Int) = Unit

      override fun defect(text: String, start: Int, end: Int) = Unit

      override fun ping() = Unit

      override fun pong() = Unit

      override fun eof() = Unit

      override fun unknown() = Unit
    },
  )
  return values
}

fun threadValues(name: String): List<ThreadStreamValue> = ThreadStreamCodec(T1).let { codec -> chunkValues(Golden.wire(name), codec::decode) }

fun shellValues(name: String): List<ShellStreamValue> = ShellStreamCodec().let { codec -> chunkValues(Golden.wire(name), codec::decode) }

/** A copy with the member at [path] replaced, or removed when [value] is null. */
fun JsonObject.replacing(vararg path: String, value: JsonElement?): JsonObject {
  val key = path.first()
  if (path.size == 1) return JsonObject(if (value == null) this - key else this + (key to value))
  return JsonObject(this + (key to (getValue(key) as JsonObject).replacing(*path.drop(1).toTypedArray(), value = value)))
}

fun JsonObject.replacing(vararg path: String, value: String): JsonObject = replacing(*path, value = JsonPrimitive(value))

fun JsonObject.replacing(vararg path: String, value: Long): JsonObject = replacing(*path, value = JsonPrimitive(value))

fun JsonObject.replacing(vararg path: String, value: Boolean): JsonObject = replacing(*path, value = JsonPrimitive(value))
