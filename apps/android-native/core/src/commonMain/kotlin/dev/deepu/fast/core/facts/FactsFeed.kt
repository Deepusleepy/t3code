package dev.deepu.fast.core.facts

import dev.deepu.fast.core.EnvironmentId
import dev.deepu.fast.core.engine.CachedConfig
import dev.deepu.fast.core.engine.ConfigMemory
import dev.deepu.fast.core.engine.HeldConfig
import dev.deepu.fast.core.engine.ServerInfo
import dev.deepu.fast.core.engine.SessionIdentity
import dev.deepu.fast.core.engine.SessionPort
import dev.deepu.fast.core.engine.ShellView
import dev.deepu.fast.core.engine.SubscribeWire
import dev.deepu.fast.core.engine.WireSession
import dev.deepu.fast.core.lane.wire.HostConfig
import dev.deepu.fast.core.wire.JsonReader
import dev.deepu.fast.core.wire.WireFault
import kotlin.coroutines.cancellation.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.withContext

/**
 * Publishes one host's facts from its accepted sessions, and is the only writer of the host's
 * [ConfigMemory] and stored config: a digest is committed, in memory and on disk, only together
 * with the facts it describes.
 */
internal class FactsFeed(
  private val environment: EnvironmentId,
  private val sessions: StateFlow<SessionPort?>,
  private val shell: StateFlow<ShellView>,
  private val published: MutableStateFlow<Map<EnvironmentId, HostFacts>>,
  private val favoriteReceipt: StateFlow<FavoriteReceipt?>,
  private var storedText: String?,
  private var savedCache: String?,
  private val memory: ConfigMemory,
  private val saveFacts: suspend (facts: String, cache: String?) -> Unit,
  private val saveCache: suspend (cache: String?) -> Unit,
  private val onError: (Throwable) -> Unit,
  private val invalidate: suspend () -> Unit,
) {
  private var storedRead = false
  private var stored: HostConfig? = null
  private var savedFacts: HostConfig? = null
  private var shown: HostFacts? = null
  private var shownConfig: HostConfig? = null

  suspend fun collect() {
    val projects = shell.map { it.state?.projects }.distinctUntilChanged { a, b -> a === b }
    combine(configs(), projects) { base, rows ->
      if (rows == null || rows.isEmpty) base else base.copy(projects = projectsOf(rows))
    }.collect { next ->
      published.update { it + (environment to (favoriteReceipt.value?.applyTo(next) ?: next)) }
    }
  }

  private fun configs() = channelFlow {
    sessions.collectLatest { session ->
      if (session == null) invalidate()
      val info = session?.let { infoOf(it) }
      if (info == null) {
        (shownConfig ?: storedConfig())?.let { show(it, null) }?.let { send(it) }
        return@collectLatest
      }
      take(info, session, info.identity)?.let { send(it) }
      session.laterConfigs.collect { update ->
        invalidate()
        take(update, session, info.identity)?.let { send(it) }
      }
    }
  }

  private suspend fun take(info: ServerInfo, session: SessionPort, identity: SessionIdentity): HostFacts? {
    val delta = info.delta
    if (delta != null) {
      if (delta.type == "checkStampsUpdated") {
        val prior = shown ?: return null
        val checks = delta.checks()
        if (checks.all { (provider, stamp) -> prior.providerChecks[provider] == stamp }) return null
        return prior.copy(providerChecks = prior.providerChecks + checks).also { shown = it }
      }
      val updated = shownConfig?.let { runCatching { delta.apply(it) }.getOrNull() }
      if (updated == null) {
        forgetDigest()
        return askedInFull(session)?.let { take(it, session, identity) }
      }
      if (updated == shownConfig) return null
      info.config = Result.success(updated)
    }
    if (info.unchanged) {
      val held = memory.held()?.takeIf { it.cache.digest == info.digest && it.cache.environmentId == environment.value && it.cache.reader == memory.appBuild }
      val config = held?.let { it.facts ?: storedConfig() }?.takeIf { it.environment.environmentId == environment }
      if (config == null) {
        forgetDigest()
        return askedInFull(session)?.let { take(it, session, identity) }
      }
      val next = show(config, identity) ?: shown ?: return null
      val checks = info.stamps.orEmpty()
      if (next.providerChecks == checks) return next
      return next.copy(providerChecks = checks).also { shown = it }
    }
    val config = info.config?.getOrElse { onError(it); null }
    if (config == null) {
      forgetDigest()
      return (shownConfig ?: storedConfig())?.let { show(it, null) }
    }
    val checks = if (delta != null) shown?.providerChecks.orEmpty() else emptyMap()
    val next = show(config, identity)?.let { facts ->
      if (checks.isEmpty()) facts else facts.copy(providerChecks = checks.filterKeys { key -> config.providers.any { it.instanceId == key } }).also { shown = it }
    }
    if (shownConfig != config) {
      forgetDigest()
      return next
    }
    val resolvedDigest = info.digest ?: info.pendingDigest?.await()?.also { info.digest = it }
    val cache = resolvedDigest?.let { CachedConfig.of(info, it, environment.value, memory.appBuild) }
    memory.commit(cache?.let { HeldConfig(it, config) })
    persist(config, cache?.encodeJson())
    return next
  }

  private fun show(config: HostConfig, identity: SessionIdentity?): HostFacts? {
    val prior = shown
    if (prior != null && shownConfig == config) {
      if (prior.confirmedSession === identity) return null
      return prior.copy(live = identity != null, confirmedSession = identity).also { shown = it }
    }
    val projected = try {
      config.facts(environment, null, live = identity != null, session = identity)
    } catch (failure: WireFault) {
      onError(failure)
      return prior?.copy(live = false, confirmedSession = null)?.also { shown = it }
    }
    shownConfig = config
    shown = projected
    return projected
  }

  /** The facts stored at startup, read once. Their digest is kept only if they read. */
  private suspend fun storedConfig(): HostConfig? {
    if (storedRead) return stored
    storedRead = true
    val text = storedText ?: return null
    storedText = null
    val config = read(text)
    stored = config
    savedFacts = config
    val held = memory.held()
    if (held != null && held.facts == null) {
      if (config != null) memory.replace(held, HeldConfig(held.cache, config)) else forgetDigest()
    }
    return config
  }

  private suspend fun forgetDigest() {
    memory.commit(null)
    if (savedCache != null) save(null) { saveCache(null) }
  }

  private suspend fun persist(config: HostConfig, cache: String?) {
    storedConfig()
    val factsSame = savedFacts == config
    if (factsSame && savedCache == cache) return
    save(cache) {
      if (factsSame) saveCache(cache) else saveFacts(StringBuilder(4096).also(config::write).toString(), cache)
      savedFacts = config
    }
  }

  private suspend fun save(cache: String?, write: suspend () -> Unit) =
    withContext(NonCancellable) {
      try {
        write()
        savedCache = cache
      } catch (cancelled: CancellationException) {
        throw cancelled
      } catch (failure: Exception) {
        onError(failure)
      }
    }

  private fun read(text: String): HostConfig? =
    try {
      HostConfig.read(JsonReader(text).poolStrings()).takeIf { it.environment.environmentId == environment }
    } catch (failure: RuntimeException) {
      onError(failure)
      null
    }

  private suspend fun askedInFull(session: SessionPort): ServerInfo? {
    val info =
      try {
        session.call(SubscribeWire.CONFIG, "{}", WireSession::readConfig)
      } catch (cancelled: CancellationException) {
        throw cancelled
      } catch (failure: Exception) {
        onError(failure)
        return null
      }
    if (info.unchanged || info.environmentId != environment.value) {
      onError(IllegalStateException("full config for ${info.environmentId} answered on ${environment.value}"))
      return null
    }
    return info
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
