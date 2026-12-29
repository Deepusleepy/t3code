package dev.deepu.fast.core.engine

import dev.deepu.fast.core.evidence.JsonTree
import dev.deepu.fast.core.evidence.JsonTree.Arr
import dev.deepu.fast.core.evidence.JsonTree.Obj
import dev.deepu.fast.core.lane.wire.HostConfig
import dev.deepu.fast.core.wire.JsonReader
import dev.deepu.fast.core.wire.JsonWriter
import dev.deepu.fast.core.wire.KeyTable
import dev.deepu.fast.core.wire.readMembers
import kotlin.concurrent.Volatile
import kotlin.concurrent.atomics.AtomicReference
import kotlin.concurrent.atomics.ExperimentalAtomicApi

/** The identity part of a host config whose digest [digest] the app may offer, as read by app build [reader]. */
internal data class CachedConfig(
  val digest: String,
  val environmentId: String,
  val build: String,
  val migration: Int?,
  val threadMarker: Boolean,
  val shellMarker: Boolean,
  val ackWindow: Int?,
  val reader: String,
) {
  fun toUnchangedInfo(facts: HostConfig?): ServerInfo =
    ServerInfo(build, migration, threadMarker, shellMarker, ackWindow).also {
      it.environmentId = environmentId
      it.digest = digest
      it.unchanged = true
      if (facts != null) it.config = Result.success(facts)
    }

  fun encodeJson(): String =
    buildString(160) {
      append("{\"r\":")
      JsonWriter.quote(this, "2:$reader")
      append(",\"d\":")
      JsonWriter.quote(this, digest)
      append(",\"e\":")
      JsonWriter.quote(this, environmentId)
      append(",\"b\":")
      JsonWriter.quote(this, build)
      if (migration != null) append(",\"m\":").append(migration)
      append(",\"t\":").append(threadMarker)
      append(",\"s\":").append(shellMarker)
      if (ackWindow != null) append(",\"a\":").append(ackWindow)
      append('}')
    }

  companion object {
    fun of(info: ServerInfo, digest: String, environmentId: String, reader: String): CachedConfig =
      CachedConfig(digest, environmentId, info.build, info.migration, info.threadMarker, info.shellMarker, info.ackWindow, reader)

    /** Null unless [text] was written by app build [reader] for [environmentId]. */
    fun decodeJson(text: String, environmentId: String, reader: String): CachedConfig? =
      try {
        val r = JsonReader(text)
        var writtenBy: String? = null
        var digest: String? = null
        var envId: String? = null
        var build: String? = null
        var migration: Int? = null
        var threadMarker = false
        var shellMarker = false
        var ackWindow: Int? = null
        r.readMembers(Keys) { key ->
          when (key) {
            Keys.r -> writtenBy = r.readString()
            Keys.d -> digest = r.readString()
            Keys.e -> envId = r.readString()
            Keys.b -> build = r.readString()
            Keys.m -> migration = if (r.readNull()) null else r.readInt()
            Keys.t -> threadMarker = r.readBoolean()
            Keys.s -> shellMarker = r.readBoolean()
            Keys.a -> ackWindow = if (r.readNull()) null else r.readInt()
            else -> r.skipValue()
          }
        }
        val d = digest?.takeIf { it.isNotEmpty() }
        val b = build?.takeIf { it.isNotEmpty() }
        if (writtenBy == "2:$reader" && envId == environmentId && d != null && b != null) CachedConfig(d, environmentId, b, migration, threadMarker, shellMarker, ackWindow, reader) else null
      } catch (_: RuntimeException) {
        null
      }

    private object Keys : KeyTable("cachedConfig") {
      val r = key("r")
      val d = required("d")
      val e = required("e")
      val b = required("b")
      val m = key("m")
      val t = key("t")
      val s = key("s")
      val a = key("a")
    }
  }
}

/** A digest and exactly the facts it describes. [facts] is null while they are the stored facts, not read yet. */
internal class HeldConfig(val cache: CachedConfig, val facts: HostConfig?)

/**
 * The config digest a host's next socket may offer. Only the accepted session's facts feed commits
 * to it, so a digest never outlives the facts it describes.
 */
@OptIn(ExperimentalAtomicApi::class)
internal class ConfigMemory(val environmentId: String, val appBuild: String, initial: HeldConfig? = null) {
  private val held = AtomicReference(initial)

  fun held(): HeldConfig? = held.load()

  fun commit(next: HeldConfig?) = held.store(next)

  fun replace(expected: HeldConfig, next: HeldConfig?): Boolean = held.compareAndSet(expected, next)

  @Volatile var streamUnsupported: Boolean = false

  companion object {
    /** The stored pair, when both halves are present and the cache was written by this app build. */
    fun restored(environmentId: String, appBuild: String, cacheText: String?, hasStoredFacts: Boolean): ConfigMemory {
      val cache = if (hasStoredFacts) cacheText?.let { CachedConfig.decodeJson(it, environmentId, appBuild) } else null
      return ConfigMemory(environmentId, appBuild, cache?.let { HeldConfig(it, null) })
    }
  }
}

/** What upstream's `serverConfigSnapshotDigest` answers for the same config: FNV-1a over its JSON with sorted keys, without what changes by itself. */
object ConfigDigest {
  private val PER_CONNECT = setOf("serverTime", "lastEventLoopStall", "environmentThemes", "usageLimitSources", "hostPressure")
  private val COMPACT_FORM = setOf("modelCapabilityProfiles", "keybindingsOverridesOnly")
  private val PER_CHECK = setOf("checkedAt", "loadedCatalogDigest")
  private val CATALOG = setOf("slashCommands", "skills")
  private val CHECKED_AT = setOf("checkedAt")
  private val PROFILE_ID = setOf("optionProfileId")

  /** Null for a config that cannot be offered again. */
  fun ofConfigJson(text: String, start: Int = 0, end: Int = text.length, compact: Boolean = false): String? {
    val config = JsonTree.parse(text, start, end) as? Obj ?: return null
    if (config["sparseSettings"] != null) return null
    val profiles = if (compact) (config["modelCapabilityProfiles"] as? Obj)?.takeIf { it.members.isNotEmpty() } else null
    return canonicalDigest(config.without(if (compact) PER_CONNECT + COMPACT_FORM else PER_CONNECT).with("providers") { all -> all.each { provider(it, profiles) } })
  }

  internal fun canonicalDigest(value: JsonTree): String = Fnv().also { it.add(value) }.hash.toULong().toString(16).padStart(16, '0')

  private fun provider(provider: Obj, profiles: Obj?): Obj {
    val kept =
      provider
        .without(if (provider["catalogDigest"] != null) PER_CHECK + CATALOG else PER_CHECK)
        .with("usageLimits") { (it as? Obj)?.without(CHECKED_AT) ?: it }
        .with("versionAdvisory") { (it as? Obj)?.without(CHECKED_AT) ?: it }
    if (profiles == null) return kept
    val models = { all: JsonTree -> all.each { model -> model.with("capabilities") { withOptions(it, profiles) } } }
    return kept.with("models", models).with("workspaceSnapshots") { all -> all.each { it.with("models", models) } }
  }

  private fun withOptions(capabilities: JsonTree, profiles: Obj): JsonTree {
    val profile = (capabilities as? Obj)?.string("optionProfileId") ?: return capabilities
    val kept = capabilities.without(PROFILE_ID).members
    return Obj(profiles[profile]?.let { kept + ("optionDescriptors" to it) } ?: kept)
  }

  private fun Obj.without(keys: Set<String>) = Obj(members.filter { it.first !in keys })

  private fun Obj.with(key: String, change: (JsonTree) -> JsonTree) = Obj(members.map { if (it.first == key) key to change(it.second) else it })

  private fun JsonTree.each(change: (Obj) -> Obj): JsonTree = if (this is Arr) Arr(items.map { if (it is Obj) change(it) else it }) else this

  private class Fnv {
    var hash = -3750763034362895579L
      private set

    fun add(value: JsonTree) {
      when (value) {
        is JsonTree.Str -> quoted(value.value)
        is JsonTree.Literal -> add(value.text)
        is Arr -> {
          add("[")
          value.items.forEachIndexed { at, item ->
            if (at > 0) add(",")
            add(item)
          }
          add("]")
        }
        is Obj -> {
          add("{")
          value.members.sortedBy { it.first }.forEachIndexed { at, (key, member) ->
            if (at > 0) add(",")
            quoted(key)
            add(":")
            add(member)
          }
          add("}")
        }
      }
    }

    private fun quoted(text: String) {
      add("\"")
      if (text.any { it < ' ' || it == '"' || it == '\\' || it.isSurrogate() }) add(escaped(text)) else add(text)
      add("\"")
    }

    private fun add(text: String) {
      var next = hash
      for (char in text) {
        next = (next xor (char.code and 0xFF).toLong()) * PRIME
        next = (next xor (char.code ushr 8).toLong()) * PRIME
      }
      hash = next
    }
  }

  /** As `JSON.stringify`, which also escapes half of a surrogate pair. */
  private fun escaped(text: String): String {
    val quoted = JsonWriter.quote(text)
    return buildString(quoted.length) {
      for (at in 1 until quoted.length - 1) {
        val char = quoted[at]
        val isHalfPair = if (char.isHighSurrogate()) !quoted[at + 1].isLowSurrogate() else char.isLowSurrogate() && !quoted[at - 1].isHighSurrogate()
        if (isHalfPair) append("\\u").append(char.code.toString(16)) else append(char)
      }
    }
  }

  private const val PRIME = 1099511628211L
}
