package dev.deepu.fast.core.facts

import dev.deepu.fast.core.EnvironmentId
import dev.deepu.fast.core.engine.ServerInfo
import dev.deepu.fast.core.engine.SessionPort
import dev.deepu.fast.core.engine.ShellView
import dev.deepu.fast.core.lane.wire.HostConfig
import dev.deepu.fast.core.wire.JsonReader
import kotlin.concurrent.atomics.AtomicReference
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import kotlin.coroutines.cancellation.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

/**
 * Keeps one host's [HostFacts] in [published]: first what was stored, then what each session's
 * config reply says, with the projects of the host's shell. A changed reply is stored as the
 * picked wire text; an unchanged one writes nothing.
 */
@OptIn(ExperimentalAtomicApi::class)
internal class FactsFeed(
  private val environment: EnvironmentId,
  private val sessions: StateFlow<SessionPort?>,
  private val shell: StateFlow<ShellView>,
  private val published: MutableStateFlow<Map<EnvironmentId, HostFacts>>,
  private val stored: suspend () -> String?,
  private val save: suspend (String) -> Unit,
  private val onError: (Throwable) -> Unit,
) {
  private class Known(val config: HostConfig, val live: Boolean)

  private val known = AtomicReference<Known?>(null)

  /** Publishes [storedText] at once, so the facts are there before this returns. */
  fun start(scope: CoroutineScope, storedText: String?): Job {
    storedText?.let(::restore)
    return scope.launch {
      if (storedText == null) stored()?.let(::restore)
      launch { shell.map { it.state?.projects }.distinctUntilChanged { a, b -> a === b }.collect { publish() } }
      sessions.collectLatest { session -> if (session != null) heard(session) }
    }
  }

  /** Publishes again from the shell as it is now. */
  fun publish() {
    val current = known.load() ?: return
    published.update { all -> all + (environment to current.config.facts(environment, shell.value.state?.projects, current.live)) }
  }

  private fun restore(text: String) {
    val config =
      try {
        HostConfig.read(JsonReader(text))
      } catch (failure: RuntimeException) {
        onError(failure)
        return
      }
    known.compareAndSet(null, Known(config, live = false))
    publish()
  }

  private suspend fun heard(session: SessionPort) {
    val info: ServerInfo =
      try {
        session.info.await()
      } catch (cancelled: CancellationException) {
        throw cancelled
      } catch (lost: Exception) {
        return
      }
    val config = info.config?.getOrElse { onError(it); null } ?: return
    val before = known.exchange(Known(config, live = true))
    publish()
    if (before?.config == config) return
    try {
      save(StringBuilder(2048).also(config::write).toString())
    } catch (cancelled: CancellationException) {
      throw cancelled
    } catch (failure: Exception) {
      onError(failure)
    }
  }
}
