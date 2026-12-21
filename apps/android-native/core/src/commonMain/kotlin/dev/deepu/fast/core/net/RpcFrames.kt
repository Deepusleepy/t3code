package dev.deepu.fast.core.net

import dev.deepu.fast.core.wire.JsonReader
import dev.deepu.fast.core.wire.JsonWriter
import dev.deepu.fast.core.wire.KeyTable
import dev.deepu.fast.core.wire.WireFault
import dev.deepu.fast.core.wire.readMembers

class MalformedWire(message: String) : RuntimeException(message)

sealed interface ServerFrame {
  data class Chunk(val requestId: String, val valuesRaw: String) : ServerFrame

  data class Exit(val requestId: String, val result: ExitResult) : ServerFrame

  data class Defect(val defect: String) : ServerFrame

  data object Ping : ServerFrame

  data object Pong : ServerFrame

  data object Eof : ServerFrame

  data class Unknown(val tag: String?) : ServerFrame
}

sealed interface ExitResult {
  data class Success(val raw: String) : ExitResult

  data class Failure(val causes: List<FailureCause>) : ExitResult
}

sealed interface FailureCause {
  data class Fail(val tag: String?, val causeTag: String?, val raw: String) : FailureCause

  data class Die(val defect: String) : FailureCause

  data class Interrupt(val fiberId: String) : FailureCause

  data class Other(val raw: String) : FailureCause
}

fun ExitResult.Failure.describe(): String =
  causes.joinToString("; ") {
    when (it) {
      is FailureCause.Fail -> "Fail ${it.raw}"
      is FailureCause.Die -> "Die ${it.defect}"
      is FailureCause.Interrupt -> "Interrupt"
      is FailureCause.Other -> "Other ${it.raw}"
    }
  }

object RpcFrames {
  fun parse(text: String): List<ServerFrame> {
    val r = JsonReader(text)
    return try {
      val out =
        if (r.isArray()) {
          val list = ArrayList<ServerFrame>()
          r.beginArray()
          while (r.nextElement()) list.add(parseFrame(r))
          list
        } else {
          listOf(parseFrame(r))
        }
      r.expectEnd()
      out
    } catch (fault: WireFault) {
      throw MalformedWire(fault.message ?: "malformed frame")
    }
  }

  private fun parseFrame(r: JsonReader): ServerFrame {
    if (!r.isObject()) throw MalformedWire("frame is not an object")
    var tag: String? = null
    var requestId: String? = null
    var valuesRaw: String? = null
    var exit: ExitResult? = null
    var defect: String? = null
    r.readMembers(RpcFrameKeys) { key ->
      when (key) {
        RpcFrameKeys.tag -> tag = if (r.isString()) r.readString() else null.also { r.skipValue() }
        RpcFrameKeys.requestId -> requestId = if (r.isString()) r.readString() else r.readRaw()
        RpcFrameKeys.values -> valuesRaw = if (r.isArray()) r.readRaw() else throw MalformedWire("chunk without values")
        RpcFrameKeys.exit -> exit = if (r.isObject()) parseExit(r) else throw MalformedWire("exit without body")
        RpcFrameKeys.defect -> defect = r.readRaw()
      }
    }
    return when (tag) {
      "Chunk" -> ServerFrame.Chunk(requestId ?: throw MalformedWire("missing requestId"), valuesRaw ?: throw MalformedWire("chunk without values"))
      "Exit" -> ServerFrame.Exit(requestId ?: throw MalformedWire("missing requestId"), exit ?: throw MalformedWire("exit without body"))
      "Defect" -> ServerFrame.Defect(defect ?: "null")
      "Ping" -> ServerFrame.Ping
      "Pong" -> ServerFrame.Pong
      "Eof" -> ServerFrame.Eof
      else -> ServerFrame.Unknown(tag)
    }
  }

  internal fun parseExit(r: JsonReader): ExitResult = parseExit(r) { it.readRaw() }

  internal fun <T> parseExitValue(r: JsonReader, onSuccess: (JsonReader) -> T, onFailure: (ExitResult.Failure) -> T): T {
    if (!r.isObject()) throw MalformedWire("exit without body")
    var tag: String? = null
    var valueStart = -1
    var valueEnd = -1
    var causes: List<FailureCause>? = null
    r.beginObject()
    while (true) {
      val key = r.nextKey(ExitKeys)
      if (key == JsonReader.END) break
      when (key) {
        ExitKeys.tag -> tag = if (r.isString()) r.readString() else null.also { r.skipValue() }
        ExitKeys.value -> {
          r.peek()
          valueStart = r.pos
          r.skipValue()
          valueEnd = r.pos
        }
        ExitKeys.cause -> {
          if (r.isArray()) {
            val list = ArrayList<FailureCause>()
            r.beginArray()
            while (r.nextElement()) list.add(parseCause(r))
            causes = list
          } else {
            r.skipValue()
          }
        }
        else -> r.skipValue()
      }
    }
    return when (tag) {
      "Success" -> {
        if (valueStart >= 0) {
          val resume = r.pos
          val sub = JsonReader(r.text, valueStart, valueEnd)
          val result = onSuccess(sub)
          r.pos = resume
          result
        } else {
          onSuccess(JsonReader("null"))
        }
      }
      "Failure" -> onFailure(ExitResult.Failure(causes ?: emptyList()))
      else -> throw MalformedWire("unknown exit $tag")
    }
  }

  private fun parseExit(r: JsonReader, readSuccess: (JsonReader) -> String): ExitResult =
    parseExitValue(r, onSuccess = { ExitResult.Success(readSuccess(it)) }, onFailure = { it })

  internal fun parseCause(r: JsonReader): FailureCause {
    r.peek()
    val start = r.pos
    if (!r.isObject()) return FailureCause.Other(r.readRaw())
    var tag: String? = null
    var errorStart = -1
    var errorEnd = -1
    var defect = "null"
    var fiberId = "null"
    r.beginObject()
    while (true) {
      val key = r.nextKey(CauseKeys)
      if (key == JsonReader.END) break
      when (key) {
        CauseKeys.tag -> tag = if (r.isString()) r.readString() else null.also { r.skipValue() }
        CauseKeys.error -> {
          r.peek()
          errorStart = r.pos
          r.skipValue()
          errorEnd = r.pos
        }
        CauseKeys.defect -> defect = r.readRaw()
        CauseKeys.fiberId -> fiberId = r.readRaw()
        else -> r.skipValue()
      }
    }
    val end = r.pos
    return when (tag) {
      "Fail" ->
        if (errorStart >= 0) parseFailError(r.text, errorStart, errorEnd)
        else FailureCause.Fail(null, null, "null")
      "Die" -> FailureCause.Die(defect)
      "Interrupt" -> FailureCause.Interrupt(fiberId)
      else -> FailureCause.Other(r.text.substring(start, end))
    }
  }

  private fun parseFailError(text: String, start: Int, end: Int): FailureCause.Fail {
    val raw = text.substring(start, end)
    val er = JsonReader(text, start, end)
    if (!er.isObject()) return FailureCause.Fail(null, null, raw)
    var errTag: String? = null
    var causeTag: String? = null
    er.beginObject()
    while (true) {
      val key = er.nextKey(FailErrorKeys)
      if (key == JsonReader.END) break
      when (key) {
        FailErrorKeys.tag -> errTag = if (er.isString()) er.readString() else null.also { er.skipValue() }
        FailErrorKeys.cause -> {
          if (er.isObject()) {
            var nestedTag: String? = null
            var nestedName: String? = null
            er.beginObject()
            while (true) {
              val ck = er.nextKey(FailErrorCauseKeys)
              if (ck == JsonReader.END) break
              when (ck) {
                FailErrorCauseKeys.tag -> nestedTag = if (er.isString()) er.readString() else null.also { er.skipValue() }
                FailErrorCauseKeys.name -> nestedName = if (er.isString()) er.readString() else null.also { er.skipValue() }
                else -> er.skipValue()
              }
            }
            causeTag = nestedTag ?: nestedName
          } else {
            er.skipValue()
          }
        }
        else -> er.skipValue()
      }
    }
    return FailureCause.Fail(errTag, causeTag, raw)
  }

  fun request(id: String, tag: String, payloadJson: String): String =
    buildString(payloadJson.length + tag.length + id.length + 52) {
      append("{\"_tag\":\"Request\",\"id\":")
      JsonWriter.quote(this, id)
      append(",\"tag\":")
      JsonWriter.quote(this, tag)
      append(",\"payload\":")
      append(payloadJson)
      append(",\"headers\":[]}")
    }

  fun ack(requestId: String): String = buildString(requestId.length + 32) {
    append("{\"_tag\":\"Ack\",\"requestId\":")
    JsonWriter.quote(this, requestId)
    append('}')
  }

  fun interrupt(requestId: String): String = buildString(requestId.length + 38) {
    append("{\"_tag\":\"Interrupt\",\"requestId\":")
    JsonWriter.quote(this, requestId)
    append('}')
  }

  const val PING: String = """{"_tag":"Ping"}"""
}

private object RpcFrameKeys : KeyTable("frame") {
  val tag = key("_tag")
  val requestId = key("requestId")
  val values = key("values")
  val exit = key("exit")
  val defect = key("defect")
}

private object ExitKeys : KeyTable("exit") {
  val tag = key("_tag")
  val value = key("value")
  val cause = key("cause")
}

private object CauseKeys : KeyTable("cause") {
  val tag = key("_tag")
  val error = key("error")
  val defect = key("defect")
  val fiberId = key("fiberId")
}

private object FailErrorKeys : KeyTable("error") {
  val tag = key("_tag")
  val cause = key("cause")
}

private object FailErrorCauseKeys : KeyTable("errorCause") {
  val tag = key("_tag")
  val name = key("name")
}
