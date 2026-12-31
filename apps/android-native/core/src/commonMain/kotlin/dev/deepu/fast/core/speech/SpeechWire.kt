package dev.deepu.fast.core.speech

import dev.deepu.fast.core.EnvironmentId
import dev.deepu.fast.core.auth.Origin
import dev.deepu.fast.core.net.HttpRequest
import dev.deepu.fast.core.net.HttpResponse
import dev.deepu.fast.core.net.HttpTransport
import dev.deepu.fast.core.wire.JsonReader
import dev.deepu.fast.core.wire.JsonWriter.quote
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

enum class Availability { Ready, Offline, Unsupported, MissingModel, Busy, Checking }

data class TranscriptionHost(
  val id: EnvironmentId?,
  val name: String,
  val availability: Availability,
  val pcm16: Boolean = false,
) {
  companion object {
    fun device(available: Boolean) =
      TranscriptionHost(null, "This device", if (available) Availability.Ready else Availability.Unsupported)

    fun remote(
      id: EnvironmentId,
      name: String,
      connected: Boolean,
      voiceTranscription: Boolean,
      voicePcm16: Boolean = false,
      status: Availability? = null,
    ) = TranscriptionHost(
      id, name,
      when {
        !connected -> Availability.Offline
        !voiceTranscription -> Availability.Unsupported
        else -> status ?: Availability.Checking
      },
      voicePcm16,
    )
  }
}

enum class SynthesisProvider { local, xai, openrouter, elevenlabs }

data class Voice(
  val provider: SynthesisProvider,
  val model: String = "",
  val voice: String = "",
  val speed: Double = 1.0,
  val language: String = "auto",
) {
  init {
    require(model.length <= 160 && voice.length <= 160 && speed in 0.7..1.5 && language.length in 2..16)
  }
}

class ResolvedVoice(val voice: Voice, val playbackRate: Float)

object SpeechWire {
  const val sampleRate = 16_000
  const val maxText = 32_000

  private fun ByteArray.putInt(offset: Int, value: Int) {
    for (i in 0..3) this[offset + i] = (value ushr (8 * i)).toByte()
  }

  fun upload(samples: ShortArray, pcm16: Boolean, language: String = "auto"): ByteArray {
    require(samples.isNotEmpty() && language.length in 2..16)
    val metadata = """{"speechLanguage":${quote(language)},"speechTranslateToEnglish":false,"speechCustomWords":[],"speechRemoveFillerWords":true,"speechSilenceFiltering":true}""".encodeToByteArray()
    val start = metadata.size + 4
    val bytes = ByteArray(start + samples.size * (if (pcm16) 2 else 4))
    bytes.putInt(0, if (pcm16) metadata.size or Int.MIN_VALUE else metadata.size)
    metadata.copyInto(bytes, 4)
    for (i in samples.indices) {
      val sample = samples[i].toInt()
      if (pcm16) {
        bytes[start + 2 * i] = sample.toByte()
        bytes[start + 2 * i + 1] = (sample shr 8).toByte()
      } else {
        bytes.putInt(start + 4 * i, (sample / 32768f).toBits())
      }
    }
    return bytes
  }

  fun synthesis(text: String, voice: Voice, from: Int? = null): String = buildString {
    require(text.length in 1..maxText && (from == null || from >= 0))
    append("""{"text":${quote(text)},"model":${quote(voice.model)},"voice":${quote(voice.voice)},"speed":${voice.speed},"language":${quote(voice.language)}""")
    if (from != null) append(""","from":$from""")
    append('}')
  }

  fun chunks(text: String, limit: Int = maxText): Sequence<String> = sequence {
    require(limit in 2..maxText)
    var start = 0
    while (start < text.length) {
      var end = minOf(start + limit, text.length)
      if (end < text.length) {
        val split = (end - 1 downTo start + limit / 2).firstOrNull { text[it].isWhitespace() }
        if (split != null) end = split + 1
        else if (text[end - 1].isHighSurrogate()) end--
      }
      yield(text.substring(start, end))
      start = end
    }
  }

  private inline fun members(json: String, read: JsonReader.(String) -> Unit) {
    val reader = JsonReader(json)
    reader.beginObject()
    while (true) reader.read(reader.nextKeyString() ?: break)
    reader.expectEnd()
  }

  private fun JsonReader.speedOverrides(): Map<String, Boolean> {
    val overrides = mutableMapOf<String, Boolean>()
    beginArray()
    while (nextElement()) {
      beginObject()
      var id: String? = null
      var applied: Boolean? = null
      while (true) {
        when (nextKeyString() ?: break) {
          "id" -> id = readString()
          "speedAppliedByProvider" -> applied = readBoolean()
          else -> skipValue()
        }
      }
      if (id != null && applied != null) overrides[id] = applied
    }
    return overrides
  }

  internal fun resolveVoice(json: String, voice: Voice): ResolvedVoice {
    var defaultModel = ""
    var providerSpeed: Boolean? = null
    var overrides = emptyMap<String, Boolean>()
    members(json) {
      when (it) {
        "defaultModel" -> defaultModel = readString()
        "speedAppliedByProvider" -> providerSpeed = readBoolean()
        "models" -> overrides = speedOverrides()
        else -> skipValue()
      }
    }
    val model = voice.model.ifEmpty { defaultModel }
    val applied = overrides[model] ?: requireNotNull(providerSpeed)
    return ResolvedVoice(voice.copy(model = model), if (applied) 1f else voice.speed.toFloat())
  }

  fun status(json: String): Availability {
    var supported = false
    var state: String? = null
    members(json) {
      when (it) {
        "supported" -> supported = readBoolean()
        "state" -> state = readString()
        else -> skipValue()
      }
    }
    return when {
      !supported -> Availability.Unsupported
      state == "ready" -> Availability.Ready
      state == "transcribing" -> Availability.Busy
      state == "missing-model" -> Availability.MissingModel
      else -> Availability.Unsupported
    }
  }

  private fun field(json: String, name: String): String {
    var value: String? = null
    members(json) { if (it == name) value = readString() else skipValue() }
    return requireNotNull(value)
  }

  fun transcript(json: String) = field(json, "text")

  fun audioPath(json: String) = buildString {
    val token = field(json, "token")
    require(token.isNotBlank())
    append("/api/voice/synthesis/audio?token=")
    val hex = "0123456789ABCDEF"
    for (byte in token.encodeToByteArray()) {
      val b = byte.toInt() and 255
      val c = b.toChar()
      if (c in 'a'..'z' || c in 'A'..'Z' || c in '0'..'9' || c in "-_.~") append(c)
      else append('%').append(hex[b shr 4]).append(hex[b and 15])
    }
  }
}

fun interface SpeechUpload {
  suspend fun post(request: HttpRequest, bytes: ByteArray): HttpResponse
}

class SpeechService(
  val id: EnvironmentId,
  private val origin: Origin,
  private val http: HttpTransport,
  private val upload: SpeechUpload,
) {
  private fun HttpResponse.success(): String {
    check(code in 200..299)
    return body
  }

  suspend fun status() = SpeechWire.status(http.execute(HttpRequest("GET", "${origin.value}/api/voice/status")).success())

  suspend fun transcribe(host: TranscriptionHost, samples: ShortArray): String {
    require(host.id == id && host.availability == Availability.Ready)
    val request = HttpRequest("POST", "${origin.value}/api/voice/transcribe", contentType = "application/octet-stream")
    val bytes = withContext(Dispatchers.Default) { SpeechWire.upload(samples, host.pcm16) }
    return SpeechWire.transcript(upload.post(request, bytes).success())
  }

  suspend fun resolve(voice: Voice): ResolvedVoice {
    if (voice.speed == 1.0) return ResolvedVoice(voice, 1f)
    val url = "${origin.value}/api/voice/synthesis/${voice.provider.name}/models"
    return SpeechWire.resolveVoice(http.execute(HttpRequest("GET", url)).success(), voice)
  }

  suspend fun stream(text: String, voice: Voice): String {
    val url = "${origin.value}/api/voice/synthesis/${voice.provider.name}/stream"
    val request = HttpRequest("POST", url, body = SpeechWire.synthesis(text, voice), contentType = "application/json")
    return origin.value + SpeechWire.audioPath(http.execute(request).success())
  }
}
