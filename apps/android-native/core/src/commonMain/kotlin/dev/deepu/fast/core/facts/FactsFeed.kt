package dev.deepu.fast.core.facts

import dev.deepu.fast.core.EnvironmentId
import dev.deepu.fast.core.engine.ConfigMemory
import dev.deepu.fast.core.engine.ServerInfo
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
  private var storedCacheText: String?,
  private val configMemory: ConfigMemory,
  private val saveFactsAndCache: suspend (String, String?) -> Unit,
  private val saveCacheOnly: suspend (String) -> Unit,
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
      val info = session?.let { infoOf(it) }
      val text = storedText
      storedText = null
      if (info?.unchanged == true) {
        val prior = base
        if (prior != null) {
          if (!prior.live) {
            val confirmed = prior.copy(live = true)
            base = confirmed
            emit(confirmed)
          }
          return@collect
        }
        val config = info.config?.getOrNull() ?: text?.let(::read) ?: return@collect
        configMemory.rememberHostConfig(config)
        val next = config.facts(environment, null, live = true)
        previous = config
        base = next
        emit(next)
        return@collect
      }
      val live = info?.config?.getOrElse { onError(it); null }
      val config = live ?: text?.let(::read)
      if (config == null) {
        if (info != null) persistCacheOnly()
        return@collect
      }
      if (live == null) configMemory.rememberHostConfig(config)
      val prior = base
      if (prior != null && previous == config) {
        if (live != null) {
          if (!prior.live) {
            val confirmed = prior.copy(live = true)
            base = confirmed
            emit(confirmed)
          }
          persistCacheOnly()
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
    val cacheText = configMemory.cached?.encodeJson()
    val encoded = StringBuilder(text?.length?.coerceAtLeast(2048) ?: 4096).also(config::write).toString()
    val factsSame = text != null && (encoded == text || read(text) == config)
    val cacheSame = cacheText == null || cacheText == storedCacheText
    if (factsSame && cacheSame) return
    try {
      if (factsSame) {
        if (cacheText != null) {
          saveCacheOnly(cacheText)
          storedCacheText = cacheText
        }
      } else {
        saveFactsAndCache(encoded, cacheText)
        storedCacheText = cacheText
      }
    } catch (cancelled: CancellationException) {
      throw cancelled
    } catch (failure: Exception) {
      onError(failure)
    }
  }

  private suspend fun persistCacheOnly() {
    val cacheText = configMemory.cached?.encodeJson() ?: return
    if (cacheText == storedCacheText) return
    try {
      saveCacheOnly(cacheText)
      storedCacheText = cacheText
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

  private suspend fun infoOf(session: SessionPort): ServerInfo? =
    try {
      session.info.await()
    } catch (cancelled: CancellationException) {
      throw cancelled
    } catch (_: Exception) {
      null
    }
}
