package dev.deepu.fast.core.sidechat

import dev.deepu.fast.core.ItemId
import dev.deepu.fast.core.ThreadId
import dev.deepu.fast.core.domain.Visibility
import dev.deepu.fast.core.wire.JsonReader
import dev.deepu.fast.core.wire.JsonWriter.quote

data class SecretField(
  val name: String,
  val label: String,
  val placeholder: String? = null,
  val secret: Boolean = true,
  val optional: Boolean = false,
)

enum class SecretStatus { Pending, Saved, Declined, Cancelled }

fun interface SecretTransport {
  suspend fun send(method: String, borrowedPayload: CharArray)
}

data class SecretRequest(
  val threadId: ThreadId,
  val itemId: ItemId,
  val label: String,
  val reason: String,
  val status: SecretStatus,
  val visibility: Visibility,
  val file: Boolean = false,
  val url: String? = null,
  val placeholder: String? = null,
  val fields: List<SecretField>? = null,
) {
  val answerable = status == SecretStatus.Pending && visibility == Visibility.Local
  val inputs = fields ?: listOf(SecretField("", label, placeholder))

  init {
    require(threadId.value.isNotBlank() && itemId.value.isNotBlank() && label.isNotBlank())
    require(inputs.isNotEmpty() && inputs.distinctBy { it.name }.size == inputs.size)
    require(fields == null || fields.all { it.name.isNotBlank() && it.label.isNotBlank() })
  }

  fun canSubmit(hasValue: (Int) -> Boolean): Boolean =
    answerable && inputs.indices.all { inputs[it].optional || hasValue(it) } &&
      inputs.indices.any(hasValue)

  suspend fun decline(transport: SecretTransport) {
    check(answerable)
    val answer = """$header{"type":"decline"}}"""
    send(answer.length, transport) { answer.toCharArray(it) }
  }

  suspend fun submit(values: List<CharArray>, transport: SecretTransport) {
    try {
      require(values.size == inputs.size)
      val ranges = values.map { value ->
        value.indexOfFirst { !it.isWhitespace() }..value.indexOfLast { !it.isWhitespace() }
      }
      require(canSubmit { ranges[it].first >= 0 })
      val present = values.indices.filter { ranges[it].first >= 0 }
      val start = header + if (fields == null) """{"type":"save","secret":""" else """{"type":"save","values":{"""
      val end = if (fields == null) "}}" else "}}}"
      val keys = present.map { if (fields == null) "" else quote(inputs[it].name) + ":" }
      val size = start.length + end.length + keys.sumOf { it.length } + present.size - 1 +
        present.sumOf { 2 + 6 * (ranges[it].last - ranges[it].first + 1) }
      send(size, transport) { payload ->
        start.toCharArray(payload)
        var offset = start.length
        for ((index, field) in present.withIndex()) {
          if (index > 0) payload[offset++] = ','
          keys[index].toCharArray(payload, offset)
          offset += keys[index].length
          payload[offset++] = '"'
          for (i in ranges[field]) {
            val code = values[field][i].code
            payload[offset++] = '\\'
            payload[offset++] = 'u'
            for (shift in 12 downTo 0 step 4) payload[offset++] = "0123456789abcdef"[(code shr shift) and 15]
          }
          payload[offset++] = '"'
        }
        end.toCharArray(payload, offset)
      }
    } finally {
      values.forEach { it.fill('\u0000') }
    }
  }

  private val header get() = """{"threadId":${quote(threadId.value)},"turnItemId":${quote(itemId.value)},"answer":"""

  private suspend inline fun send(size: Int, transport: SecretTransport, encode: (CharArray) -> Unit) {
    val payload = CharArray(size)
    try {
      encode(payload)
      transport.send("secrets.answerRequest", payload)
    } finally {
      payload.fill('\u0000')
    }
  }
}

fun decodeSecretRequest(json: String, visibility: Visibility): SecretRequest =
  decodeSecretRequest(JsonReader(json), visibility) { readString().trim() }

internal fun decodeSecretRequest(reader: JsonReader, visibility: Visibility, readId: JsonReader.() -> String): SecretRequest = with(reader) {
  var thread: String? = null
  var item: String? = null
  var label: String? = null
  var reason: String? = null
  var status: SecretStatus? = null
  var file = false
  var url: String? = null
  var placeholder: String? = null
  var fields: List<SecretField>? = null
  var type: String? = null
  beginObject()
  while (true) {
    when (nextKeyString() ?: break) {
      "type" -> type = readString()
      "threadId" -> thread = readId()
      "id" -> item = readId()
      "label" -> label = readString().trim()
      "reason" -> reason = readString()
      "url" -> url = readString()
      "placeholder" -> placeholder = readString()
      "delivery" -> {
        require(readString() == "file")
        file = true
      }
      "secretStatus" -> status = when (readString()) {
        "pending" -> SecretStatus.Pending
        "saved" -> SecretStatus.Saved
        "declined" -> SecretStatus.Declined
        "cancelled" -> SecretStatus.Cancelled
        else -> fail("Unknown secret status")
      }
      "fields" -> {
        beginArray()
        fields = buildList { while (nextElement()) add(readField()) }
      }
      else -> skipValue()
    }
  }
  expectEnd()
  require(type == "secret_request")
  SecretRequest(
    ThreadId(requireNotNull(thread)), ItemId(requireNotNull(item)), requireNotNull(label),
    requireNotNull(reason), requireNotNull(status), visibility, file, url, placeholder, fields,
  )
}

private fun JsonReader.readField(): SecretField {
  var name: String? = null
  var label: String? = null
  var placeholder: String? = null
  var secret = true
  var optional = false
  beginObject()
  while (true) {
    when (nextKeyString() ?: break) {
      "name" -> name = readString().trim()
      "label" -> label = readString().trim()
      "placeholder" -> placeholder = readString()
      "secret" -> secret = readBoolean()
      "optional" -> optional = readBoolean()
      else -> skipValue()
    }
  }
  return SecretField(requireNotNull(name), requireNotNull(label), placeholder, secret, optional)
}
