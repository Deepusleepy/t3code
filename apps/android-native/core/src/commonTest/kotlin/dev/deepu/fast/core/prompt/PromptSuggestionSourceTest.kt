package dev.deepu.fast.core.prompt

import dev.deepu.fast.core.RunId
import dev.deepu.fast.core.ThreadId
import dev.deepu.fast.core.domain.RecordMap
import dev.deepu.fast.core.domain.RunStatus
import dev.deepu.fast.core.domain.Timestamp
import dev.deepu.fast.core.engine.WireSession
import dev.deepu.fast.core.net.RpcFrames
import dev.deepu.fast.core.net.WireListener
import dev.deepu.fast.core.net.WireSocket
import dev.deepu.fast.core.net.WireSocketFactory
import kotlin.test.*
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.launchIn
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.test.*

@OptIn(ExperimentalCoroutinesApi::class)
class PromptSuggestionSourceTest {
  private val config = "subscribeServerConfig"
  private val method = PromptSuggestionCodec.method
  private val run = PromptRun(RunId("r"), RunStatus.Completed, Timestamp(1))
  private val offer = PromptSuggestion(run.id, "Review changes")
  private val activity = PromptActivity(run, RecordMap.empty())
  private val on = """{"type":"settingsUpdated","payload":{"settings":{"promptSuggestionsEnabled":true}}}"""
  private val off = """{"type":"snapshot","config":{"settings":{"promptSuggestionsEnabled":false}}}"""

  private class Socket : WireSocketFactory, WireSocket {
    private lateinit var listener: WireListener
    val frames = mutableListOf<String>()
    fun requests(method: String) = frames.filter { """"tag":"$method"""" in it }
    fun id(method: String) = requests(method).last().substringAfter("\"id\":\"").substringBefore('"')
    fun chunk(method: String, value: String) =
      listener.onMessage("""{"_tag":"Chunk","requestId":"${id(method)}","values":[$value]}""")

    fun reply(method: String, value: String) =
      listener.onMessage("""{"_tag":"Exit","requestId":"${id(method)}","exit":{"_tag":"Success","value":$value}}""")

    override fun open(url: String, headers: List<Pair<String, String>>, listener: WireListener): WireSocket {
      this.listener = listener
      listener.onOpen()
      return this
    }
    override fun send(text: String) = frames.add(text)
    override fun close() = listener.onClosed(null, null)
    override fun cancel() = close()
  }

  private inner class Fixture(val scope: TestScope) {
    val sessions = MutableStateFlow<PromptSession?>(null)
    val live = MutableStateFlow<PromptActivity?>(activity)
    var writable = true
    val source = PromptSuggestionSource(scope.backgroundScope, sessions, StandardTestDispatcher(scope.testScheduler))
    val store = source.composer(scope.backgroundScope, ThreadId("t"))

    suspend fun show(store: PromptSuggestionStore = this.store): Socket {
      store.suggestion.launchIn(scope.backgroundScope)
      val socket = connect()
      socket.chunk(config, on)
      scope.runCurrent()
      socket.chunk(method, PromptSuggestionCodec.reply(offer))
      scope.runCurrent()
      assertEquals(offer, store.suggestion.value)
      return socket
    }

    suspend fun connect(): Socket {
      val socket = Socket()
      val port = WireSession.open(socket, "ws://host", emptyList(), scope.backgroundScope, { scope.testScheduler.currentTime })
      sessions.value = PromptSession(port, { sessions.value?.port === port }, { writable }, { live })
      scope.runCurrent()
      return socket
    }
  }

  @Test
  fun onlyEnabledLiveAndObservedThreadsSubscribeAndReleaseTheLastReader() = runTest {
    val f = Fixture(this)
    val socket = f.connect()
    assertEquals(1, socket.requests(config).size)
    val a = f.store.suggestion.launchIn(backgroundScope)
    val b = f.store.suggestion.launchIn(backgroundScope)
    runCurrent()
    socket.chunk(config, """{"type":"snapshot","config":{"settings":{}}}""")
    runCurrent()
    assertFalse(f.source.update(true))
    socket.chunk(config, off)
    runCurrent()
    assertNull(f.store.suggestion.value)
    assertTrue(socket.requests(method).isEmpty())
    f.live.value = null
    socket.chunk(config, on)
    runCurrent()
    assertTrue(socket.requests(method).isEmpty())
    f.live.value = activity
    runCurrent()
    assertContains(socket.requests(method).single(), """"payload":{"threadId":"t"}""")
    val interrupt = RpcFrames.interrupt(socket.id(method))
    a.cancel()
    runCurrent()
    assertFalse(interrupt in socket.frames)
    b.cancel()
    runCurrent()
    assertTrue(interrupt in socket.frames)
    assertTrue(RpcFrames.interrupt(socket.id(config)) in socket.frames)
  }

  @Test
  fun activityIsRecheckedWithoutResubscribingAndNullClearsTheOffer() = runTest {
    val f = Fixture(this)
    val socket = f.show()
    f.live.value = activity.copy(latest = run.copy(pendingRequest = true))
    runCurrent()
    assertNull(f.store.suggestion.value)
    f.live.value = activity
    runCurrent()
    assertEquals(offer, f.store.suggestion.value)
    assertEquals(1, socket.requests(method).size)
    socket.chunk(method, "null")
    runCurrent()
    assertNull(f.store.suggestion.value)
  }

  @Test
  fun disconnectOrOptOutClearsImmediatelyAndRejectsLateFrames() = runTest {
    val f = Fixture(this)
    val first = f.show()
    f.sessions.value = null
    assertFalse(f.store.send(offer) { fail("sent on the disconnected session") })
    runCurrent()
    assertNull(f.store.suggestion.value)
    val second = f.connect()
    first.chunk(method, PromptSuggestionCodec.reply(offer))
    runCurrent()
    assertNull(f.store.suggestion.value)
    assertTrue(second.requests(method).isEmpty())
    second.chunk(config, on)
    runCurrent()
    second.chunk(method, PromptSuggestionCodec.reply(offer))
    runCurrent()
    assertEquals(offer, f.store.suggestion.value)
    second.chunk(config, off)
    runCurrent()
    assertNull(f.store.suggestion.value)
    assertTrue(RpcFrames.interrupt(second.id(method)) in second.frames)
  }

  @Test
  fun cancelledComposerRejectsLateSendEvenWithACachedOffer() = runTest {
    val f = Fixture(this)
    val job = Job(backgroundScope.coroutineContext[Job])
    val store = f.source.composer(CoroutineScope(backgroundScope.coroutineContext + job), ThreadId("t"))
    f.show(store)
    job.cancel()
    assertFalse(store.send(offer) { fail("submitted after cancellation") })
    runCurrent()
    assertFalse(store.send(offer) { fail("submitted after cancellation drained") })
  }

  @Test
  fun recreatedComposerFencesDismissedSentAndSentOverRuns() = runTest {
    val f = Fixture(this)
    val socket = f.connect()
    val settings = f.source.setting.launchIn(backgroundScope)
    runCurrent()
    socket.chunk(config, on)
    runCurrent()

    fun reopen(id: String): Pair<PromptSuggestionStore, Job> {
      val store = f.source.composer(backgroundScope, ThreadId("t"))
      f.live.value = activity.copy(latest = run.copy(id = RunId(id)))
      val observer = store.suggestion.launchIn(backgroundScope)
      runCurrent()
      socket.chunk(method, PromptSuggestionCodec.reply(offer.copy(runId = RunId(id))))
      runCurrent()
      return store to observer
    }

    for (id in listOf("dismissed", "sent", "sentOver")) {
      val (store, observer) = reopen(id)
      val shown = assertNotNull(store.suggestion.value)
      when (id) {
        "dismissed" -> store.dismiss(shown.runId)
        "sent" -> assertTrue(store.send(shown) { true })
        "sentOver" -> store.sentOverSuggestion(shown.runId)
      }
      observer.cancel()
      runCurrent()
      val (recreated, nextObserver) = reopen(id)
      assertNull(recreated.suggestion.value)
      assertFalse(recreated.send(shown) { fail() })
      nextObserver.cancel()
      runCurrent()
    }
    settings.cancel()
  }

  @Test
  fun settingsDistinguishOfflineLoadingUnsupportedAndReadOnly() = runTest {
    val f = Fixture(this)
    val states = mutableListOf<PromptSuggestionsState>()
    f.source.setting.onEach { states.add(it) }.launchIn(backgroundScope)
    runCurrent()
    assertEquals(PromptSuggestionsState.Offline, states.last())
    f.writable = false
    val socket = f.connect()
    assertEquals(PromptSuggestionsState.Loading, states.last())
    socket.chunk(config, """{"type":"snapshot","config":{"settings":{}}}""")
    runCurrent()
    assertEquals(PromptSuggestionsState.Unsupported, states.last())
    socket.chunk(config, on)
    runCurrent()
    assertEquals(PromptSuggestionsState.ReadOnly(true), states.last())
    assertFalse(f.source.update(false))
    socket.close()
    runCurrent()
    assertEquals(PromptSuggestionsState.Offline, states.last())
  }

  @Test
  fun openingSettingsOnAConnectedHostStartsLoadingUntilTheFirstSnapshot() = runTest {
    val f = Fixture(this)
    val socket = f.connect()
    val states = mutableListOf<PromptSuggestionsState>()
    f.source.setting.onEach { states.add(it) }.launchIn(backgroundScope)
    runCurrent()
    socket.chunk(config, off)
    runCurrent()
    assertEquals(listOf(PromptSuggestionsState.Loading, PromptSuggestionsState.Ready(false)), states)
  }

  @Test
  fun failedWriteRetainsTheConfirmedValueAndAllowsRetry() = runTest {
    val f = Fixture(this)
    val states = mutableListOf<PromptSuggestionsState>()
    f.source.setting.onEach { states.add(it) }.launchIn(backgroundScope)
    val socket = f.connect()
    socket.chunk(config, off)
    runCurrent()
    assertEquals(PromptSuggestionsState.Ready(false), states.last())
    val update = "server.updateSettings"
    val first = async { f.source.update(true) }
    runCurrent()
    assertEquals(PromptSuggestionsState.Ready(false, saving = true), states.last())
    assertFalse(f.source.update(true))
    assertEquals(1, socket.requests(update).size)
    socket.reply(update, """{"promptSuggestionsEnabled":false}""")
    assertFalse(first.await())
    runCurrent()
    assertEquals(PromptSuggestionsState.Ready(false, failed = true), states.last())
    val retry = async { f.source.update(true) }
    runCurrent()
    assertEquals(PromptSuggestionsState.Ready(false, saving = true), states.last())
    socket.reply(update, """{"promptSuggestionsEnabled":true}""")
    assertTrue(retry.await())
    runCurrent()
    assertEquals(PromptSuggestionsState.Ready(true), states.last())
    socket.chunk(config, off)
    runCurrent()
    assertEquals(PromptSuggestionsState.Ready(false), states.last())
  }

  @Test
  fun hostWritesRequireARecognizedSettingAndCurrentPermission() = runTest {
    val f = Fixture(this)
    f.source.setting.launchIn(backgroundScope)
    val socket = f.connect()
    val update = "server.updateSettings"
    socket.chunk(config, """{"type":"snapshot","config":{"settings":{}}}""")
    runCurrent()
    assertFalse(f.source.update(true))
    socket.chunk(config, off)
    runCurrent()
    f.writable = false
    assertFalse(f.source.update(true))
    assertTrue(socket.requests(update).isEmpty())
    f.writable = true
    val saved = async { f.source.update(true) }
    runCurrent()
    assertContains(socket.requests(update).single(), """{"patch":{"promptSuggestionsEnabled":true}}""")
    socket.reply(update, """{"promptSuggestionsEnabled":true}""")
    assertTrue(saved.await())
    assertTrue(socket.requests(method).isEmpty())
  }
}
