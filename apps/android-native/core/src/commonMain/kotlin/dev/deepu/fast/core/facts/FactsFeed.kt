package dev.deepu.fast.core.facts

import dev.deepu.fast.core.EnvironmentId
import dev.deepu.fast.core.domain.Project
import dev.deepu.fast.core.domain.RecordMap
import dev.deepu.fast.core.engine.ServerInfo
import dev.deepu.fast.core.engine.SessionPort
import dev.deepu.fast.core.engine.ShellView
import dev.deepu.fast.core.lane.wire.HostConfig
import dev.deepu.fast.core.wire.JsonReader
import kotlin.concurrent.atomics.AtomicBoolean
import kotlin.concurrent.atomics.AtomicReference
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import kotlin.coroutines.cancellation.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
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
  private class Known(val config: HostConfig, val base: HostFacts, val live: Boolean)

  private class Last(val known: Known, val projects: RecordMap<Project>?)

  private val known = AtomicReference<Known?>(null)
  private val last = AtomicReference<Last?>(null)
  private val pendingText = AtomicReference<String?>(null)
  private val watchingShell = AtomicBoolean(false)
  private val feedScope = AtomicReference<CoroutineScope?>(null)

  fun start(scope: CoroutineScope, storedText: String?, storedKnown: Boolean = false): Job {
    val job = SupervisorJob(scope.coroutineContext[Job])
    val owned = CoroutineScope(scope.coroutineContext + job)
    feedScope.store(owned)
    if (storedText != null) pendingText.store(storedText)
    owned.launch {
      if (storedText == null && !storedKnown) {
        val loaded = stored()
        if (loaded != null) {
          if (watchingShell.load()) restore(loaded) else pendingText.compareAndSet(null, loaded)
        }
      }
      sessions.collectLatest { session -> if (session != null) heard(session) }
    }
    return job
  }

  fun materialize() {
    val text = pendingText.exchange(null)
    if (text != null) restore(text)
    ensureWatchingShell()
  }

  private fun ensureWatchingShell() {
    if (watchingShell.compareAndSet(false, true)) {
      publish()
      feedScope.load()?.launch { shell.map { it.state?.projects }.distinctUntilChanged { a, b -> a === b }.collect { publish() } }
    } else if (known.load() != null) {
      publish()
    }
  }

  /** Publishes again from the shell as it is now. */
  fun publish() {
    val current = known.load() ?: return
    val projects = shell.value.state?.projects
    val prior = last.load()
    if (prior != null && prior.known === current && prior.projects === projects) return
    last.store(Last(current, projects))
    val next = if (projects == null || projects.isEmpty) current.base else current.base.copy(projects = projectsOf(projects))
    published.update { all -> all + (environment to next) }
  }

  private fun restore(text: String) {
    val config =
      try {
        HostConfig.read(JsonReader(text))
      } catch (failure: RuntimeException) {
        onError(failure)
        return
      }
    val entry = Known(config, config.facts(environment, null, live = false), live = false)
    if (known.compareAndSet(null, entry)) publish()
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
    val priorText = pendingText.exchange(null)
    val before = known.load()
    val nextBase =
      if (before != null && before.config == config) {
        if (before.live) before.base else before.base.copy(live = true)
      } else {
        config.facts(environment, null, live = true)
      }
    val prev = known.exchange(Known(config, nextBase, live = true))
    ensureWatchingShell()
    if (prev?.config == config) return
    val encoded = StringBuilder(2048).also(config::write).toString()
    if (priorText != null && (encoded == priorText || sameConfig(priorText, config))) return
    try {
      save(encoded)
    } catch (cancelled: CancellationException) {
      throw cancelled
    } catch (failure: Exception) {
      onError(failure)
    }
  }

  private fun sameConfig(text: String, config: HostConfig): Boolean =
    try {
      HostConfig.read(JsonReader(text)) == config
    } catch (_: RuntimeException) {
      false
    }
}
