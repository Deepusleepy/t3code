package dev.deepu.fast.core.facts

import dev.deepu.fast.core.EnvironmentId
import dev.deepu.fast.core.engine.SessionPort
import dev.deepu.fast.core.engine.ShellView
import dev.deepu.fast.core.lane.wire.HostConfig
import dev.deepu.fast.core.wire.JsonReader
import kotlin.coroutines.cancellation.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update

internal class FactsFeed(
  private val environment: EnvironmentId,
  private val sessions: StateFlow<SessionPort?>,
  private val shell: StateFlow<ShellView>,
  private val published: MutableStateFlow<Map<EnvironmentId, HostFacts>>,
  private var storedText: String?,
  private val save: suspend (String) -> Unit,
  private val onError: (Throwable) -> Unit,
) {
  suspend fun collect() {
    val projects = shell.map { it.state?.projects }.distinctUntilChanged { a, b -> a === b }
    combine(configs(), projects) { base, rows ->
      if (rows == null || rows.isEmpty) base else base.copy(projects = projectsOf(rows))
    }.collect { next -> published.update { it + (environment to next) } }
  }

  private fun configs() = flow {
    var previous: HostConfig? = null
    var base: HostFacts? = null
    sessions.collect { session ->
      val live = session?.let { configOf(it) }
      val text = storedText
      storedText = null
      val config = live ?: text?.let(::read) ?: return@collect
      val prior = base
      if (prior != null && previous == config) {
        if (!prior.live) {
          val confirmed = prior.copy(live = true)
          base = confirmed
          emit(confirmed)
        }
        return@collect
      }
      val next = config.facts(environment, null, live = live != null)
      previous = config
      base = next
      emit(next)
      if (live != null) persist(live, text)
    }
  }

  private suspend fun persist(config: HostConfig, text: String?) {
    val encoded = StringBuilder(2048).also(config::write).toString()
    if (text != null && (encoded == text || read(text) == config)) return
    try {
      save(encoded)
    } catch (cancelled: CancellationException) {
      throw cancelled
    } catch (failure: Exception) {
      onError(failure)
    }
  }

  private fun read(text: String): HostConfig? =
    try {
      HostConfig.read(JsonReader(text))
    } catch (failure: RuntimeException) {
      onError(failure)
      null
    }

  private suspend fun configOf(session: SessionPort): HostConfig? {
    val info = try {
      session.info.await()
    } catch (cancelled: CancellationException) {
      throw cancelled
    } catch (_: Exception) {
      return null
    }
    return info.config?.getOrElse { onError(it); null }
  }
}
