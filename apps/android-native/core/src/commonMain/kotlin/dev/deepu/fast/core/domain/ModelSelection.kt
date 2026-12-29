package dev.deepu.fast.core.domain

import dev.deepu.fast.core.wire.JsonReader
import dev.deepu.fast.core.wire.JsonWriter
import dev.deepu.fast.core.wire.KeyTable
import dev.deepu.fast.core.wire.readMembers

data class ModelSelection(val instanceId: String?, val model: String, val options: List<ModelOption>? = null)

data class ModelOption(val id: String, val value: OptionValue)

sealed interface OptionValue {
  data class Text(val text: String) : OptionValue
  data class Flag(val enabled: Boolean) : OptionValue
}

fun List<ModelOption>.encodeOptions(): String = buildString {
  append('[')
  for ((index, option) in this@encodeOptions.withIndex()) {
    if (index > 0) append(',')
    append("{\"id\":")
    JsonWriter.quote(this, option.id)
    append(",\"value\":")
    when (val value = option.value) {
      is OptionValue.Text -> JsonWriter.quote(this, value.text)
      is OptionValue.Flag -> append(value.enabled)
    }
    append('}')
  }
  append(']')
}

private object OptionKeys : KeyTable() {
  val id = key("id")
  val value = key("value")
}

internal fun JsonReader.optionValue(): OptionValue? =
  if (isString()) OptionValue.Text(readString()) else when (readRaw()) {
    "true" -> OptionValue.Flag(true)
    "false" -> OptionValue.Flag(false)
    else -> null
  }

internal fun JsonReader.modelOptions(): List<ModelOption>? {
  if (readNull()) return null
  val result = ArrayList<ModelOption>()
  fun keep(id: String?, value: OptionValue?) {
    if (!id.isNullOrBlank() && value != null) {
      if (result.size >= 256) fail("too many options")
      result.add(ModelOption(id, value))
    }
  }
  if (isObject()) {
    beginObject()
    while (true) {
      val id = nextKeyString()?.trim() ?: break
      val value = optionValue()
      keep(id, if (value is OptionValue.Text) value.text.trim().takeIf { it.isNotEmpty() }?.let(OptionValue::Text) else value)
    }
  } else {
    beginArray()
    while (nextElement()) {
      if (!isObject()) {
        skipValue()
        continue
      }
      var id: String? = null
      var value: OptionValue? = null
      readMembers(OptionKeys) {
        when (it) {
          OptionKeys.id -> id = readStringOrNull()
          OptionKeys.value -> value = optionValue()
        }
      }
      keep(id, value)
    }
  }
  return result
}

fun decodeOptions(text: String?): List<ModelOption>? = text?.let { JsonReader(it).run { modelOptions().also { expectEnd() } } }
