package dev.deepu.fast.core.speech

import dev.deepu.fast.core.EnvironmentId
import dev.deepu.fast.core.MessageId
import dev.deepu.fast.core.ThreadId
import dev.deepu.fast.core.ThreadRef
import dev.deepu.fast.core.auth.Origin
import dev.deepu.fast.core.net.HttpRequest
import dev.deepu.fast.core.net.HttpResponse
import kotlin.coroutines.Continuation
import kotlin.coroutines.resume
import kotlin.coroutines.suspendCoroutine
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

@OptIn(ExperimentalCoroutinesApi::class)
class SpeechTest {
  private val env = EnvironmentId("home")
  private val thread = ThreadRef(env, ThreadId("chat"))
  private val remote = TranscriptionHost.remote(env, "Desktop", true, true, true, Availability.Ready)
  private val local = TranscriptionHost.device(true)
  private val settings = SpeechSettings(true, env)

  @Test fun uploadFramesUseUtf8LengthsAndLittleEndianSamplesForBothHostGenerations() {
    val samples = shortArrayOf(-32768, 16384)
    for (pcm16 in listOf(true, false)) {
      val bytes = SpeechWire.upload(samples, pcm16, "中文")
      val size = (bytes[0].toInt() and 255) + (bytes[1].toInt() shl 8)
      assertEquals(if (pcm16) -128 else 0, bytes[3].toInt())
      val options = Json.parseToJsonElement(bytes.decodeToString(4, size + 4)).jsonObject
      assertEquals("中文", options["speechLanguage"]!!.jsonPrimitive.content)
      assertEquals("true", options["speechSilenceFiltering"].toString())
      assertEquals("[]", options["speechCustomWords"].toString())
      val expected = if (pcm16) listOf(0, -128, 0, 64) else listOf(0, 0, -128, -65, 0, 0, 0, 63)
      assertEquals(expected, bytes.drop(size + 4).map { it.toInt() })
    }
  }

  @Test fun serviceUsesBinaryVoiceHttpAndOnePurposeStreamToken() = runTest {
    val requests = mutableListOf<HttpRequest>()
    val service = SpeechService(env, Origin("https", "home", null), {
      requests += it
      HttpResponse(200, if (it.method == "GET") """{"supported":true,"model":"tiny","state":"ready"}""" else """{"token":"a+&/="}""")
    }) { request, bytes ->
      assertEquals("https://home/api/voice/transcribe", request.url)
      assertEquals("application/octet-stream", request.contentType)
      assertTrue(bytes[3] < 0)
      HttpResponse(200, """{"text":"hello"}""")
    }
    assertEquals(Availability.Ready, service.status())
    assertEquals("hello", service.transcribe(remote, shortArrayOf(1)))
    val url = service.stream("Hello\n\"world\"", Voice(SynthesisProvider.xai))
    assertEquals("https://home/api/voice/synthesis/audio?token=a%2B%26%2F%3D", url)
    assertEquals("https://home/api/voice/synthesis/xai/stream", requests.last().url)
    val payload = Json.parseToJsonElement(requests.last().body!!).jsonObject
    assertEquals("Hello\n\"world\"", payload["text"]!!.jsonPrimitive.content)
    assertEquals(setOf("text", "model", "voice", "speed", "language"), payload.keys)
    assertEquals(listOf("GET", "POST"), requests.map { it.method })
  }

  @Test fun speedUsesTheSelectedModelsSynthesisCapability() = runTest {
    val requests = mutableListOf<HttpRequest>()
    val service = SpeechService(env, Origin("https", "home", null), {
      requests += it
      val catalog = """{"models":[{"id":"slow","speedAppliedByProvider":false},{"id":"fast"}],"defaultModel":"slow","speedAppliedByProvider":true}"""
      HttpResponse(200, if (it.method == "GET") catalog else """{"token":"audio"}""")
    }) { _, _ -> error("Unexpected upload") }
    val voice = Voice(SynthesisProvider.local, speed = 1.25)
    val resolved = service.resolve(voice)
    assertEquals(1.25f, resolved.playbackRate)
    assertEquals(HttpRequest("GET", "https://home/api/voice/synthesis/local/models"), requests.single())
    service.stream("Hello", resolved.voice)
    assertEquals("slow", Json.parseToJsonElement(requests.last().body!!).jsonObject["model"]!!.jsonPrimitive.content)
    assertEquals(1f, service.resolve(voice.copy(model = "fast")).playbackRate)
  }

  @Test fun chunkBoundariesPreserveWordsAndUnicodeWithinProviderLimits() {
    val text = "a".repeat(31999) + "🎤 test"
    val parts = SpeechWire.chunks(text).toList()
    assertEquals(text, parts.joinToString(""))
    assertEquals(31999, parts.first().length)
    val voice = Voice(SynthesisProvider.local)
    assertFailsWith<IllegalArgumentException> { SpeechWire.synthesis(text, voice) }
    assertFailsWith<IllegalArgumentException> { voice.copy(speed = 1.6) }
    assertTrue(SpeechWire.synthesis("hi", voice, 1).endsWith(""","from":1}"""))
  }

  @Test fun unavailableHostsNeverRedirectRecordings() = runTest {
    assertEquals(Availability.MissingModel, SpeechWire.status("""{"state":"missing-model","supported":true}"""))
    assertEquals(Availability.Unsupported, SpeechWire.status("""{"supported":false,"reason":"unsupported"}"""))
    val inputs = mutableListOf<TranscriptionHost>()
    val controller = DictationController(this, { host, _, _ -> inputs += host; "" }) { _, _ -> error("blank") }
    val offline = TranscriptionHost.remote(env, "Home", false, true, status = Availability.Ready)
    val unsupported = TranscriptionHost.remote(env, "Home", true, false, status = Availability.Ready)
    for (host in listOf(offline, unsupported, TranscriptionHost.device(false))) {
      assertEquals(settings, settings.select(host))
      controller.start(thread, SpeechSettings(true, host.id), listOf(host))
    }
    controller.start(thread, settings, listOf(local))
    controller.start(thread, settings.copy(enabled = false), listOf(remote))
    runCurrent()
    assertTrue(inputs.isEmpty())
    controller.start(thread, settings.select(local), listOf(local, remote))
    runCurrent()
    assertEquals(listOf(local), inputs)
    assertEquals(DictationState.NoSpeech, controller.state.value)
  }

  @Test fun lateCompletionCannotChangeTheNextRecordingOrInsertIntoAnotherThread() = runTest {
    val drafts = mutableListOf<Pair<ThreadRef, String>>()
    val pending = mutableListOf<Continuation<String>>()
    val controller = DictationController(this, { _, stop, _ ->
      stop.await()
      suspendCoroutine { pending += it }
    }) { ref, text -> drafts += ref to text }
    controller.start(thread, settings, listOf(remote))
    controller.stop()
    runCurrent()
    assertEquals(DictationState.Transcribing, controller.state.value)
    controller.cancel()
    val next = thread.copy(threadId = ThreadId("next"))
    controller.start(next, settings, listOf(remote))
    pending.single().resume("stale")
    runCurrent()
    assertEquals(DictationState.Recording, controller.state.value)
    controller.stop()
    runCurrent()
    pending.last().resume(" new ")
    runCurrent()
    assertEquals(listOf(next to "new"), drafts)
  }

  @Test fun playbackIsExclusiveAndFencesStaleStartsAcrossChunkChangesAndStop() = runTest {
    val starts = mutableListOf<() -> Unit>()
    val completions = mutableListOf<CompletableDeferred<Unit>>()
    val chunks = mutableListOf<String>()
    var paused = false
    val speaker = object : Speaker {
      override val chunkLimit = 4
      override suspend fun play(text: String, started: () -> Unit) {
        chunks += text
        starts += started
        CompletableDeferred<Unit>().also { completions += it }.await()
      }
      override fun pause() { paused = true }
      override fun resume() { paused = false }
      override fun stop() { paused = false }
    }
    val controller = ReadAloudController(this, speaker)
    val a = MessageId("a")
    val b = MessageId("b")
    controller.toggle(a, "test")
    runCurrent()
    controller.toggle(b, "abcdefgh")
    runCurrent()
    starts.first()()
    assertEquals(Playback.Idle, controller.state.value.forMessage(a))
    assertEquals(Playback.Loading, controller.state.value.forMessage(b))
    starts.last()()
    controller.toggle(b, "")
    assertTrue(paused)
    assertEquals(Playback.Paused, controller.state.value.playback)
    controller.toggle(b, "")
    assertEquals(Playback.Playing, controller.state.value.playback)
    completions.last().complete(Unit)
    runCurrent()
    assertEquals(listOf("test", "abcd", "efgh"), chunks)
    completions.last().completeExceptionally(IllegalStateException())
    runCurrent()
    assertEquals(Playback.Error, controller.state.value.playback)
    controller.toggle(b, "ok")
    runCurrent()
    controller.stop()
    starts.last()()
    assertEquals(ReadAloudState(), controller.state.value)
  }
}
