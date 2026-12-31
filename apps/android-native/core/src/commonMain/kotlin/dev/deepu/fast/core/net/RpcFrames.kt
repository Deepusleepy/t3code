package dev.deepu.fast.core.net

import dev.deepu.fast.core.wire.JsonReader
import dev.deepu.fast.core.wire.JsonWriter
import dev.deepu.fast.core.wire.KeyTable
import dev.deepu.fast.core.wire.WireFault
import dev.deepu.fast.core.wire.readMembers
import dev.deepu.fast.core.wire.stringOrSkipped

sealed interface ExitResult {
  data class Failure(val causes: List<FailureCause>) : ExitResult
}

sealed interface FailureCause {
  data class Fail(val tag: String?, val causeTag: String?, val raw: String, val code: String? = null) : FailureCause

  data class Die(val defect: String) : FailureCause

  data object Interrupt : FailureCause

  data class Other(val raw: String) : FailureCause
}

fun ExitResult.Failure.describe(): String =
  causes.joinToString("; ") {
    when (it) {
      is FailureCause.Fail -> "Fail ${it.raw}"
      is FailureCause.Die -> "Die ${it.defect}"
      FailureCause.Interrupt -> "Interrupt"
      is FailureCause.Other -> "Other ${it.raw}"
    }
  }

object RpcFrames {
  internal fun <T> parseExitValue(r: JsonReader, onSuccess: (JsonReader) -> T, onFailure: (ExitResult.Failure) -> T): T {
    var tag: String? = null
    var value: JsonReader? = null
    var causes: List<FailureCause> = emptyList()
    r.readMembers(ExitKeys) { key ->
      when (key) {
        ExitKeys.tag -> tag = r.stringOrSkipped()
        ExitKeys.value -> {
          r.peek()
          val start = r.pos
          r.skipValue()
          value = JsonReader(r.text, start, r.pos)
        }
        ExitKeys.cause ->
          if (r.isArray()) {
            r.beginArray()
            causes = buildList { while (r.nextElement()) add(parseCause(r)) }
          } else {
            r.skipValue()
          }
      }
    }
    return when (tag) {
      "Success" -> onSuccess(value ?: JsonReader("null"))
      "Failure" -> onFailure(ExitResult.Failure(causes))
      else -> throw WireFault("unknown exit $tag")
    }
  }

  private fun parseCause(r: JsonReader): FailureCause {
    val raw = r.readRaw()
    val cause = JsonReader(raw)
    if (!cause.isObject()) return FailureCause.Other(raw)
    var tag: String? = null
    var error = "null"
    var defect = "null"
    cause.readMembers(CauseKeys) { key ->
      when (key) {
        CauseKeys.tag -> tag = cause.stringOrSkipped()
        CauseKeys.error -> error = cause.readRaw()
        CauseKeys.defect -> defect = cause.readRaw()
      }
    }
    return when (tag) {
      "Fail" -> parseFailError(error)
      "Die" -> FailureCause.Die(defect)
      "Interrupt" -> FailureCause.Interrupt
      else -> FailureCause.Other(raw)
    }
  }

  private fun parseFailError(raw: String): FailureCause.Fail {
    val r = JsonReader(raw)
    var tag: String? = null
    var causeTag: String? = null
    var causeName: String? = null
    var code: String? = null
    if (r.isObject()) {
      r.readMembers(FailErrorKeys) { key ->
        when (key) {
          FailErrorKeys.code -> code = r.stringOrSkipped()
          FailErrorKeys.tag -> tag = r.stringOrSkipped()
          FailErrorKeys.cause ->
            if (r.isObject()) {
              r.readMembers(FailErrorCauseKeys) { member -> if (member == FailErrorCauseKeys.tag) causeTag = r.stringOrSkipped() else causeName = r.stringOrSkipped() }
            } else {
              r.skipValue()
            }
        }
      }
    }
    return FailureCause.Fail(tag, causeTag ?: causeName, raw, code)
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

private object ExitKeys : KeyTable("exit") {
  val tag = key("_tag")
  val value = key("value")
  val cause = key("cause")
}

private object CauseKeys : KeyTable("cause") {
  val tag = key("_tag")
  val error = key("error")
  val defect = key("defect")
}

private object FailErrorKeys : KeyTable("error") {
  val code = key("code")
  val tag = key("_tag")
  val cause = key("cause")
}

private object FailErrorCauseKeys : KeyTable("errorCause") {
  val tag = key("_tag")
  val name = key("name")
}
