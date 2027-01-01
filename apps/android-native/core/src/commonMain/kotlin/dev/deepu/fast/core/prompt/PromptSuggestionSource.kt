package dev.deepu.fast.core.prompt

import dev.deepu.fast.core.EnvironmentId
import dev.deepu.fast.core.ThreadId
import dev.deepu.fast.core.domain.RecordMap
import dev.deepu.fast.core.domain.RequestStatus
import dev.deepu.fast.core.domain.Run
import dev.deepu.fast.core.domain.RunStatus
import dev.deepu.fast.core.engine.EnvironmentEngine
import dev.deepu.fast.core.engine.SessionPort
import dev.deepu.fast.core.engine.StreamEnd
import dev.deepu.fast.core.engine.StreamSink
import dev.deepu.fast.core.prompt.PromptSuggestionCodec.configEvent
import dev.deepu.fast.core.prompt.PromptSuggestionCodec.readSettings
import dev.deepu.fast.core.prompt.PromptSuggestionCodec.readSuggestion
import dev.deepu.fast.core.runtime.LinkStatus
import dev.deepu.fast.core.runtime.Registry
import dev.deepu.fast.core.runtime.T3Core
import dev.deepu.fast.core.wire.JsonReader
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.*

internal data class PromptActivity(val latest: PromptRun, val runs: RecordMap<Run>)

internal class PromptSession(
  val port: SessionPort,
  val current: () -> Boolean,
  val canWrite: () -> Boolean,
  val activity: (ThreadId) -> Flow<PromptActivity?>,
) {
  fun live() = current() && !port.ended.isCompleted
}

sealed interface PromptSuggestionsState {
  val enabled: Boolean get() = false

  data object Loading : PromptSuggestionsState
  data object Offline : PromptSuggestionsState
  data object Unsupported : PromptSuggestionsState
  data class ReadOnly(override val enabled: Boolean) : PromptSuggestionsState
  data class Ready(
    override val enabled: Boolean,
    val saving: Boolean = false,
    val failed: Boolean = false,
  ) : PromptSuggestionsState
}

private class HostSetting(val session: PromptSession?) {
  val state = MutableStateFlow<PromptSuggestionsState>(
    if (session == null) PromptSuggestionsState.Offline else PromptSuggestionsState.Loading,
  )

  fun receive(setting: PromptSuggestionsSetting) {
    if (session == null) return
    state.update { previous ->
      when {
        !setting.supported -> PromptSuggestionsState.Unsupported
        !session.canWrite() -> PromptSuggestionsState.ReadOnly(setting.enabled)
        previous is PromptSuggestionsState.Ready && previous.enabled == setting.enabled -> previous
        else -> PromptSuggestionsState.Ready(setting.enabled)
      }
    }
  }
}

@OptIn(ExperimentalCoroutinesApi::class)
class PromptSuggestionSource internal constructor(
  private val scope: CoroutineScope,
  sessions: Flow<PromptSession?>,
  private val dispatcher: CoroutineDispatcher = Dispatchers.Default,
) {
  private val exclusions = PromptSuggestionExclusions()
  private val offline = HostSetting(null)
  private val host = sessions.transformLatest { session ->
    if (session == null || !session.live()) return@transformLatest emit(offline)
    val shown = HostSetting(session)
    emit(shown)
    session.stream("subscribeServerConfig", configRequest) { configEvent() }
      .catch { emit(null) }.collect { it?.let(shown::receive) }
    emit(offline)
  }.flowOn(dispatcher).stateIn(scope, whileObserved, null)

  val setting = host.flatMapLatest { it?.state ?: flowOf(PromptSuggestionsState.Loading) }
    .distinctUntilChanged()

  suspend fun update(enabled: Boolean): Boolean {
    val shown = host.value ?: return false
    val session = shown.session ?: return false
    val ready = shown.state.value as? PromptSuggestionsState.Ready ?: return false
    val context = currentCoroutineContext()
    fun allowed() = scope.isActive && context.isActive && host.value === shown &&
      session.live() && session.canWrite()
    if (ready.saving || !allowed()) return false
    val saving = ready.copy(saving = true, failed = false)
    if (!shown.state.compareAndSet(ready, saving)) return false
    var saved = false
    try {
      val reply = session.port.guardedCall("server.updateSettings", PromptSuggestionCodec.settingsPatch(enabled),
        { it.readSettings() }, ::allowed)
      saved = reply.supported && reply.enabled == enabled && session.live()
      return saved
    } catch (failure: CancellationException) {
      throw failure
    } catch (_: Exception) {
      return false
    } finally {
      val result = when {
        saved -> PromptSuggestionsState.Ready(enabled)
        !context.isActive -> ready
        else -> ready.copy(failed = true)
      }
      shown.state.compareAndSet(saving, result)
    }
  }

  fun composer(scope: CoroutineScope, thread: ThreadId): PromptSuggestionStore {
    val offers = host.flatMapLatest { shown ->
      val session = shown?.session ?: return@flatMapLatest flowOf(null)
      fun current() = this@PromptSuggestionSource.scope.isActive && host.value === shown &&
        shown.state.value.enabled && session.live()
      shown.state.map { it.enabled }.distinctUntilChanged().flatMapLatest enabled@{
        if (!current()) return@enabled flowOf(null)
        session.offers(thread).map { suggestion -> suggestion?.let { PromptOffer(it, ::current) } }
          .onStart { emit(null) }.catch { emit(null) }
      }
    }
    return PromptSuggestionStore(scope, offers.flowOn(dispatcher), thread, exclusions)
  }
}

@OptIn(ExperimentalCoroutinesApi::class)
private fun PromptSession.offers(thread: ThreadId): Flow<PromptSuggestion?> = channelFlow {
  val activity = activity(thread).stateIn(this)
  activity.map { it != null }.distinctUntilChanged().flatMapLatest { ready ->
    if (!ready) return@flatMapLatest flowOf(null)
    stream(PromptSuggestionCodec.method, PromptSuggestionCodec.request(thread)) { readSuggestion() }
      .onCompletion { if (it == null) emit(null) }
  }.combine(activity) { suggestion, state ->
    if (state == null || !live()) null else offeredPromptSuggestion(suggestion, state.latest, state.runs)
  }.collect { send(it) }
}

private const val configRequest = """{"omitKeybindings":true,"workspaceSnapshotsOnDemand":true,"providerCatalogsOnDemand":true}"""

private fun <T> PromptSession.stream(method: String, input: String, decode: JsonReader.() -> T) = flow {
  if (!live()) return@flow
  val chunks = Channel<String>(Channel.BUFFERED)
  val handle = port.subscribe(method, input, object : StreamSink {
    override fun chunk(text: String, start: Int, end: Int) {
      if (!chunks.trySend(text.substring(start, end)).isSuccess) chunks.close()
    }

    override fun ended(end: StreamEnd) {
      chunks.close()
    }
  })
  try {
    for (chunk in chunks) {
      val reader = JsonReader(chunk)
      reader.beginArray()
      while (reader.nextElement()) {
        if (!live()) return@flow
        emit(reader.decode())
      }
      reader.expectEnd()
      handle.caughtUp()
      handle.ack()
    }
  } finally {
    handle.cancel()
    chunks.cancel()
  }
}

@OptIn(ExperimentalCoroutinesApi::class)
fun T3Core.promptSuggestions(scope: CoroutineScope, environment: EnvironmentId): PromptSuggestionSource {
  val registry = runtime as Registry
  val sessions = environments.map { hosts ->
    registry.port(environment)?.takeIf { hosts.any { it.id == environment && it.link == LinkStatus.Online } }
  }.distinctUntilChanged().flatMapLatest { host ->
    val engine = registry.engines.find { it.owner.env == environment }
    if (host == null || engine == null) return@flatMapLatest flowOf(null)
    host.sessions.map { session ->
      session?.let {
        PromptSession(
          session,
          current = { host.sessions.value === session && engine.grantLease.isCurrent && engine.permissions.allows("orchestration:read") },
          canWrite = { engine.permissions.allows("settings:write") },
          activity = { thread -> engine.promptActivity(session, thread) },
        )
      }
    }
  }
  return PromptSuggestionSource(scope, sessions)
}

private fun EnvironmentEngine.promptActivity(session: SessionPort, thread: ThreadId): Flow<PromptActivity?> = flow {
  val identity = session.info.await().identity
  val detail = threadView(thread) ?: return@flow emit(null)
  emitAll(combine(shell, detail) { summary, view ->
    if (summary.confirmedSession !== identity || !mayRead(thread)) return@combine null
    val row = summary.state?.threads?.get(thread.value) ?: return@combine null
    val id = row.latestRunId ?: return@combine null
    val state = view.state?.takeIf { view.confirmedSession === identity }
    val pending = row.pendingRequest != null || state?.requests?.any { it.status == RequestStatus.Pending } == true
    val status = if (row.status == RunStatus.Idle) state?.runs?.get(id.value)?.status ?: row.status else row.status
    val latest = PromptRun(id, status, row.latestRunStartedAt, row.activeRunId != null || row.activityLive == true, pending)
    PromptActivity(latest, state?.runs ?: RecordMap.empty())
  }.distinctUntilChanged())
}
