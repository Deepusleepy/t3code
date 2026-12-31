package dev.deepu.fast.core.prompt

import dev.deepu.fast.core.RunId
import dev.deepu.fast.core.ThreadId
import dev.deepu.fast.core.wire.JsonReader
import dev.deepu.fast.core.wire.JsonWriter.quote
import dev.deepu.fast.core.wire.WireFault

data class PromptSuggestion(val runId: RunId, val text: String, val generatedAt: String? = null)

enum class PromptSuggestionsSetting {
  Unsupported, Off, On;

  val enabled get() = this == On
  val supported get() = this != Unsupported
}

object PromptSuggestionCodec {
  const val method = "orchestration.subscribePromptSuggestion"
  private const val key = "promptSuggestionsEnabled"

  fun request(threadId: ThreadId) = """{"threadId":${quote(threadId.value)}}"""

  fun decodeRequest(json: String): ThreadId {
    var id: String? = null
    JsonReader(json).apply {
      fields { if (it == "threadId") id = readString() else skipValue() }
      expectEnd()
    }
    return ThreadId(id?.takeIf { it.isNotBlank() } ?: throw WireFault("Missing threadId"))
  }

  fun reply(suggestion: PromptSuggestion?): String {
    if (suggestion == null) return "null"
    return buildString {
      append("""{"runId":""").append(quote(suggestion.runId.value))
      append(""","text":""").append(quote(suggestion.text))
      suggestion.generatedAt?.let { append(""","generatedAt":""").append(quote(it)) }
      append('}')
    }
  }

  fun decodeReply(json: String): PromptSuggestion? = JsonReader(json).run {
    val suggestion = readSuggestion()
    expectEnd()
    suggestion
  }

  internal fun JsonReader.readSuggestion(): PromptSuggestion? {
    if (readNull()) return null
    var id: String? = null
    var text: String? = null
    var generatedAt: String? = null
    fields {
      when (it) {
        "runId" -> id = readString()
        "text" -> text = readString()
        "generatedAt" -> generatedAt = readStringOrNull()
        else -> skipValue()
      }
    }
    return PromptSuggestion(
      RunId(id?.takeIf { it.isNotBlank() } ?: throw WireFault("Missing runId")),
      text ?: throw WireFault("Missing suggestion text"),
      generatedAt,
    )
  }

  fun settingsPatch(enabled: Boolean) = """{"patch":{"$key":$enabled}}"""

  fun settings(json: String) = JsonReader(json).run {
    val setting = readSettings()
    expectEnd()
    setting
  }

  internal fun JsonReader.readSettings(): PromptSuggestionsSetting {
    var setting = PromptSuggestionsSetting.Unsupported
    fields {
      when {
        it == key && isBoolean() -> setting = if (readBoolean()) PromptSuggestionsSetting.On else PromptSuggestionsSetting.Off
        else -> skipValue()
      }
    }
    return setting
  }

  internal fun JsonReader.configEvent(): PromptSuggestionsSetting? {
    var type: String? = null
    var setting = PromptSuggestionsSetting.Unsupported
    fields {
      when (it) {
        "type" -> type = readString()
        "config", "payload" -> fields { field ->
          if (field == "settings") setting = readSettings() else skipValue()
        }
        else -> skipValue()
      }
    }
    return when (type) {
      "snapshot", "compactSnapshot", "settingsUpdated" -> setting
      else -> null
    }
  }

  private inline fun JsonReader.fields(read: JsonReader.(String) -> Unit) {
    beginObject()
    while (true) read(nextKeyString() ?: break)
  }
}
