package dev.deepu.fast.core.engine

import dev.deepu.fast.core.lane.wire.HostConfig
import dev.deepu.fast.core.wire.JsonReader
import dev.deepu.fast.core.wire.JsonWriter
import dev.deepu.fast.core.wire.KeyTable
import dev.deepu.fast.core.wire.WireFault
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
      JsonWriter.quote(this, reader)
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
        if (writtenBy == reader && envId == environmentId && d != null && b != null) CachedConfig(d, environmentId, b, migration, threadMarker, shellMarker, ackWindow, reader) else null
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

object ConfigDigest {
  private const val FNV_OFFSET = -3750763034362895579L
  private const val FNV_PRIME = 1099511628211L
  private const val HEX = "0123456789abcdef"
  private const val OPTION_DESCRIPTORS_KEY = -1

  private class Slice(val start: Int, val end: Int)

  private class Hasher(private val text: String, start: Int, private val end: Int) {
    private var hash: Long = FNV_OFFSET
    private val reader = JsonReader(text, start, end)
    private var kStart = IntArray(64)
    private var kEnd = IntArray(64)
    private var vStart = IntArray(64)
    private var vEnd = IntArray(64)
    private var frameTop = 0
    private var syntheticKeys: ArrayList<String>? = null

    fun finish(): String {
      val chars = CharArray(16)
      var v = hash
      for (i in 15 downTo 0) {
        chars[i] = HEX[(v and 0xFL).toInt()]
        v = v ushr 4
      }
      return chars.concatToString()
    }

    private fun addSyntheticKey(value: String): Int {
      val list =
        syntheticKeys
          ?: ArrayList<String>(4).also {
            it.add("optionDescriptors")
            syntheticKeys = it
          }
      list.add(value)
      return -list.size
    }

    private fun syntheticKey(code: Int): String =
      if (code == OPTION_DESCRIPTORS_KEY) "optionDescriptors" else syntheticKeys!![-(code + 1)]

    private fun pushEntry(ks: Int, ke: Int, vs: Int, ve: Int) {
      val idx = frameTop
      if (idx == kStart.size) {
        val next = idx * 2
        kStart = kStart.copyOf(next)
        kEnd = kEnd.copyOf(next)
        vStart = vStart.copyOf(next)
        vEnd = vEnd.copyOf(next)
      }
      kStart[idx] = ks
      kEnd[idx] = ke
      vStart[idx] = vs
      vEnd[idx] = ve
      frameTop = idx + 1
    }

    private fun copyEntry(from: Int, to: Int) {
      if (from == to) return
      kStart[to] = kStart[from]
      kEnd[to] = kEnd[from]
      vStart[to] = vStart[from]
      vEnd[to] = vEnd[from]
    }

    private fun swapEntries(a: Int, b: Int) {
      val tks = kStart[a]
      val tke = kEnd[a]
      val tvs = vStart[a]
      val tve = vEnd[a]
      kStart[a] = kStart[b]
      kEnd[a] = kEnd[b]
      vStart[a] = vStart[b]
      vEnd[a] = vEnd[b]
      kStart[b] = tks
      kEnd[b] = tke
      vStart[b] = tvs
      vEnd[b] = tve
    }

    private fun compareEntries(a: Int, b: Int): Int {
      val sa = kStart[a]
      val sb = kStart[b]
      if (sa >= 0 && sb >= 0) {
        val src = text
        val la = kEnd[a] - sa
        val lb = kEnd[b] - sb
        val n = if (la < lb) la else lb
        var i = 0
        while (i < n) {
          val diff = src[sa + i].code - src[sb + i].code
          if (diff != 0) return diff
          i++
        }
        return la - lb
      }
      val keyA = if (sa < 0) syntheticKey(sa) else null
      val keyB = if (sb < 0) syntheticKey(sb) else null
      if (keyA != null && keyB != null) return keyA.compareTo(keyB)
      val src = text
      if (keyA != null) {
        val la = keyA.length
        val lb = kEnd[b] - sb
        val n = if (la < lb) la else lb
        var i = 0
        while (i < n) {
          val diff = keyA[i].code - src[sb + i].code
          if (diff != 0) return diff
          i++
        }
        return la - lb
      }
      val la = kEnd[a] - sa
      val lb = keyB!!.length
      val n = if (la < lb) la else lb
      var i = 0
      while (i < n) {
        val diff = src[sa + i].code - keyB[i].code
        if (diff != 0) return diff
        i++
      }
      return la - lb
    }

    private fun sortFrame(from: Int, to: Int) {
      val count = to - from
      if (count <= 1) return
      if (count <= 24) {
        insertionSort(from, to)
        return
      }
      quickSort(from, to - 1)
    }

    private fun insertionSort(from: Int, to: Int) {
      for (i in from + 1 until to) {
        val ks = kStart[i]
        val ke = kEnd[i]
        val vs = vStart[i]
        val ve = vEnd[i]
        var j = i - 1
        while (j >= from && compareKeyWithEntry(ks, ke, j) < 0) {
          kStart[j + 1] = kStart[j]
          kEnd[j + 1] = kEnd[j]
          vStart[j + 1] = vStart[j]
          vEnd[j + 1] = vEnd[j]
          j--
        }
        kStart[j + 1] = ks
        kEnd[j + 1] = ke
        vStart[j + 1] = vs
        vEnd[j + 1] = ve
      }
    }

    private fun compareKeyWithEntry(sa: Int, ea: Int, b: Int): Int {
      val sb = kStart[b]
      if (sa >= 0 && sb >= 0) {
        val src = text
        val la = ea - sa
        val lb = kEnd[b] - sb
        val n = if (la < lb) la else lb
        var i = 0
        while (i < n) {
          val diff = src[sa + i].code - src[sb + i].code
          if (diff != 0) return diff
          i++
        }
        return la - lb
      }
      val keyA = if (sa < 0) syntheticKey(sa) else null
      val keyB = if (sb < 0) syntheticKey(sb) else null
      if (keyA != null && keyB != null) return keyA.compareTo(keyB)
      val src = text
      if (keyA != null) {
        val la = keyA.length
        val lb = kEnd[b] - sb
        val n = if (la < lb) la else lb
        var i = 0
        while (i < n) {
          val diff = keyA[i].code - src[sb + i].code
          if (diff != 0) return diff
          i++
        }
        return la - lb
      }
      val la = ea - sa
      val lb = keyB!!.length
      val n = if (la < lb) la else lb
      var i = 0
      while (i < n) {
        val diff = src[sa + i].code - keyB[i].code
        if (diff != 0) return diff
        i++
      }
      return la - lb
    }

    private fun quickSort(lo: Int, hi: Int) {
      var low = lo
      var high = hi
      while (high - low > 16) {
        val mid = (low + high) ushr 1
        if (compareEntries(mid, low) < 0) swapEntries(mid, low)
        if (compareEntries(high, low) < 0) swapEntries(high, low)
        if (compareEntries(mid, high) < 0) swapEntries(mid, high)
        val pivotKs = kStart[high]
        val pivotKe = kEnd[high]
        var i = low - 1
        for (j in low until high) {
          if (compareKeyWithEntry(pivotKs, pivotKe, j) >= 0) {
            i++
            if (i != j) swapEntries(i, j)
          }
        }
        val p = i + 1
        swapEntries(p, high)
        if (p - low < high - p) {
          quickSort(low, p - 1)
          low = p + 1
        } else {
          quickSort(p + 1, high)
          high = p - 1
        }
      }
      if (high > low) insertionSort(low, high + 1)
    }

    private fun keyEquals(index: Int, literal: String): Boolean {
      val s = kStart[index]
      if (s < 0) return syntheticKey(s) == literal
      val len = kEnd[index] - s
      return len == literal.length && text.regionMatches(s, literal, 0, len)
    }

    private fun feedChar(ch: Char) {
      val code = ch.code
      var h = hash
      h = (h xor (code and 0xFF).toLong()) * FNV_PRIME
      h = (h xor ((code ushr 8) and 0xFF).toLong()) * FNV_PRIME
      hash = h
    }

    private fun feedSlice(start: Int, end: Int) {
      val src = text
      var h = hash
      var i = start
      while (i < end) {
        val code = src[i++].code
        h = (h xor (code and 0xFF).toLong()) * FNV_PRIME
        h = (h xor ((code ushr 8) and 0xFF).toLong()) * FNV_PRIME
      }
      hash = h
    }

    private fun feedKey(index: Int) {
      val s = kStart[index]
      if (s < 0) {
        feedEscapedString(syntheticKey(s))
      } else {
        val src = text
        val endIdx = kEnd[index]
        var h = hash
        h = (h xor '"'.code.toLong()) * FNV_PRIME
        h = (h xor 0L) * FNV_PRIME
        var i = s
        while (i < endIdx) {
          val code = src[i++].code
          h = (h xor (code and 0xFF).toLong()) * FNV_PRIME
          h = (h xor ((code ushr 8) and 0xFF).toLong()) * FNV_PRIME
        }
        h = (h xor '"'.code.toLong()) * FNV_PRIME
        h = (h xor 0L) * FNV_PRIME
        hash = h
      }
    }

    private fun feedEscapedString(value: String) {
      feedChar('"')
      var i = 0
      val len = value.length
      while (i < len) {
        val c = value[i]
        when {
          c == '"' -> {
            feedChar('\\')
            feedChar('"')
          }
          c == '\\' -> {
            feedChar('\\')
            feedChar('\\')
          }
          c == '\b' -> {
            feedChar('\\')
            feedChar('b')
          }
          c == '\u000C' -> {
            feedChar('\\')
            feedChar('f')
          }
          c == '\n' -> {
            feedChar('\\')
            feedChar('n')
          }
          c == '\r' -> {
            feedChar('\\')
            feedChar('r')
          }
          c == '\t' -> {
            feedChar('\\')
            feedChar('t')
          }
          c.code < 0x20 -> feedUnicodeEscape(c.code)
          c.isHighSurrogate() -> {
            if (i + 1 < len && value[i + 1].isLowSurrogate()) {
              feedChar(c)
              feedChar(value[++i])
            } else {
              feedUnicodeEscape(c.code)
            }
          }
          c.isLowSurrogate() -> feedUnicodeEscape(c.code)
          else -> feedChar(c)
        }
        i++
      }
      feedChar('"')
    }

    private fun feedUnicodeEscape(code: Int) {
      feedChar('\\')
      feedChar('u')
      feedChar(HEX[(code ushr 12) and 0xF])
      feedChar(HEX[(code ushr 8) and 0xF])
      feedChar(HEX[(code ushr 4) and 0xF])
      feedChar(HEX[code and 0xF])
    }

    private fun skipWs(): Int {
      val src = text
      val lim = end
      var i = reader.pos
      while (i < lim) {
        val c = src[i]
        if (c > ' ') {
          reader.pos = i
          return c.code
        }
        if (c != ' ' && c != '\n' && c != '\r' && c != '\t') {
          reader.pos = i
          return c.code
        }
        i++
      }
      reader.pos = i
      return -1
    }

    private fun scanObjectIntoFrame() {
      if (skipWs() != '{'.code) reader.fail("expected object")
      reader.pos++
      val src = text
      val lim = end
      var first = true
      while (true) {
        var c = skipWs()
        if (c == '}'.code) {
          reader.pos++
          return
        }
        if (!first) {
          if (c != ','.code) reader.fail("expected comma")
          reader.pos++
          c = skipWs()
        }
        first = false
        if (c != '"'.code) reader.fail("expected key")
        val keyOpen = reader.pos
        var i = keyOpen + 1
        var ks = -1
        var ke = 0
        while (true) {
          if (i >= lim) reader.fail("unterminated key")
          val ch = src[i]
          if (ch == '"') {
            ks = keyOpen + 1
            ke = i
            reader.pos = i + 1
            break
          }
          val code = ch.code
          if (code == '\\'.code || code < 0x20 || (code >= 0xD800 && code <= 0xDFFF)) {
            val decoded = reader.readString()
            ks = addSyntheticKey(decoded)
            break
          }
          i++
        }
        if (skipWs() != ':'.code) reader.fail("expected colon")
        reader.pos++
        skipWs()
        val vs = reader.pos
        reader.skipValue()
        pushEntry(ks, ke, vs, reader.pos)
      }
    }

    private fun scanProfiles(start: Int): HashMap<String, Slice>? {
      reader.pos = start
      if (skipWs() != '{'.code) return null
      reader.beginObject()
      val map = HashMap<String, Slice>(8)
      while (true) {
        val key = reader.nextKeyString() ?: break
        reader.peek()
        val valStart = reader.pos
        reader.skipValue()
        map[key] = Slice(valStart, reader.pos)
      }
      return if (map.isEmpty()) null else map
    }

    fun hashCurrentValue() {
      when (skipWs()) {
        '{'.code -> hashObjectCurrent()
        '['.code -> hashArrayCurrent()
        '"'.code -> hashStringCurrent()
        else -> hashScalarCurrent()
      }
    }

    private fun hashStringCurrent() {
      val start = reader.pos
      val src = text
      val lim = end
      val savedHash = hash
      var h = savedHash
      var i = start + 1
      h = (h xor '"'.code.toLong()) * FNV_PRIME
      h = (h xor 0L) * FNV_PRIME
      while (i < lim) {
        val ch = src[i++]
        val code = ch.code
        if (code == '\\'.code || code < 0x20 || (code >= 0xD800 && code <= 0xDFFF)) {
          hash = savedHash
          feedEscapedString(reader.readString())
          return
        }
        h = (h xor (code and 0xFF).toLong()) * FNV_PRIME
        h = (h xor ((code ushr 8) and 0xFF).toLong()) * FNV_PRIME
        if (ch == '"') {
          hash = h
          reader.pos = i
          return
        }
      }
      reader.fail("unterminated string")
    }

    private fun hashScalarCurrent() {
      val src = text
      val lim = end
      var i = reader.pos
      if (i >= lim) reader.fail("expected value")
      val first = src[i]
      if (first != '-' && first != 't' && first != 'f' && first != 'n' && (first < '0' || first > '9')) {
        reader.fail("expected value")
      }
      var h = hash
      while (i < lim) {
        val ch = src[i]
        if (ch == ',' || ch == '}' || ch == ']' || ch == ' ' || ch == '\n' || ch == '\r' || ch == '\t') break
        val code = ch.code
        h = (h xor (code and 0xFF).toLong()) * FNV_PRIME
        h = (h xor ((code ushr 8) and 0xFF).toLong()) * FNV_PRIME
        i++
      }
      hash = h
      reader.pos = i
    }

    private fun hashObjectCurrent() {
      val base = frameTop
      scanObjectIntoFrame()
      val top = frameTop
      val afterObject = reader.pos
      sortFrame(base, top)
      feedChar('{')
      for (i in base until top) {
        if (i > base) feedChar(',')
        feedKey(i)
        feedChar(':')
        reader.pos = vStart[i]
        hashCurrentValue()
      }
      feedChar('}')
      frameTop = base
      reader.pos = afterObject
    }

    private fun hashArrayCurrent() {
      reader.beginArray()
      feedChar('[')
      var first = true
      while (reader.nextElement()) {
        if (!first) feedChar(',')
        first = false
        hashCurrentValue()
      }
      feedChar(']')
    }

    fun hashServerConfig(compact: Boolean): Boolean {
      val base = frameTop
      scanObjectIntoFrame()
      val rawTop = frameTop
      val afterObject = reader.pos
      var profiles: HashMap<String, Slice>? = null
      var write = base
      for (i in base until rawTop) {
        if (keyEquals(i, "sparseSettings")) {
          frameTop = base
          return false
        }
        if (
          keyEquals(i, "serverTime") ||
            keyEquals(i, "lastEventLoopStall") ||
            keyEquals(i, "environmentThemes") ||
            keyEquals(i, "usageLimitSources") ||
            keyEquals(i, "hostPressure")
        ) {
          continue
        }
        if (compact && keyEquals(i, "modelCapabilityProfiles")) {
          profiles = scanProfiles(vStart[i])
          continue
        }
        if (compact && keyEquals(i, "keybindingsOverridesOnly")) {
          continue
        }
        copyEntry(i, write++)
      }
      frameTop = write
      sortFrame(base, write)
      feedChar('{')
      for (i in base until write) {
        if (i > base) feedChar(',')
        feedKey(i)
        feedChar(':')
        reader.pos = vStart[i]
        if (keyEquals(i, "providers")) hashProvidersArrayCurrent(profiles) else hashCurrentValue()
      }
      feedChar('}')
      frameTop = base
      reader.pos = afterObject
      return true
    }

    private fun hashProvidersArrayCurrent(profiles: HashMap<String, Slice>?) {
      if (skipWs() != '['.code) {
        hashCurrentValue()
        return
      }
      reader.beginArray()
      feedChar('[')
      var first = true
      while (reader.nextElement()) {
        if (!first) feedChar(',')
        first = false
        hashProviderCurrent(profiles)
      }
      feedChar(']')
    }

    private fun hashProviderCurrent(profiles: HashMap<String, Slice>?) {
      if (skipWs() != '{'.code) {
        hashCurrentValue()
        return
      }
      val base = frameTop
      scanObjectIntoFrame()
      val rawTop = frameTop
      val afterObject = reader.pos
      var hasCatalogDigest = false
      for (i in base until rawTop) {
        if (keyEquals(i, "catalogDigest")) {
          hasCatalogDigest = true
          break
        }
      }
      var write = base
      for (i in base until rawTop) {
        if (keyEquals(i, "checkedAt") || keyEquals(i, "loadedCatalogDigest")) continue
        if (hasCatalogDigest && (keyEquals(i, "slashCommands") || keyEquals(i, "skills"))) continue
        copyEntry(i, write++)
      }
      frameTop = write
      sortFrame(base, write)
      feedChar('{')
      for (i in base until write) {
        if (i > base) feedChar(',')
        feedKey(i)
        feedChar(':')
        reader.pos = vStart[i]
        when {
          keyEquals(i, "usageLimits") || keyEquals(i, "versionAdvisory") -> hashObjectDroppingCheckedAtCurrent()
          profiles != null && keyEquals(i, "models") -> hashModelsArrayCurrent(profiles)
          profiles != null && keyEquals(i, "workspaceSnapshots") -> hashWorkspaceSnapshotsArrayCurrent(profiles)
          else -> hashCurrentValue()
        }
      }
      feedChar('}')
      frameTop = base
      reader.pos = afterObject
    }

    private fun hashObjectDroppingCheckedAtCurrent() {
      if (skipWs() != '{'.code) {
        hashCurrentValue()
        return
      }
      val base = frameTop
      scanObjectIntoFrame()
      val rawTop = frameTop
      val afterObject = reader.pos
      var write = base
      for (i in base until rawTop) {
        if (!keyEquals(i, "checkedAt")) copyEntry(i, write++)
      }
      frameTop = write
      sortFrame(base, write)
      feedChar('{')
      for (i in base until write) {
        if (i > base) feedChar(',')
        feedKey(i)
        feedChar(':')
        reader.pos = vStart[i]
        hashCurrentValue()
      }
      feedChar('}')
      frameTop = base
      reader.pos = afterObject
    }

    private fun hashWorkspaceSnapshotsArrayCurrent(profiles: HashMap<String, Slice>) {
      if (skipWs() != '['.code) {
        hashCurrentValue()
        return
      }
      reader.beginArray()
      feedChar('[')
      var first = true
      while (reader.nextElement()) {
        if (!first) feedChar(',')
        first = false
        if (skipWs() != '{'.code) {
          hashCurrentValue()
          continue
        }
        val base = frameTop
        scanObjectIntoFrame()
        val top = frameTop
        val afterObject = reader.pos
        sortFrame(base, top)
        feedChar('{')
        for (i in base until top) {
          if (i > base) feedChar(',')
          feedKey(i)
          feedChar(':')
          reader.pos = vStart[i]
          if (keyEquals(i, "models")) hashModelsArrayCurrent(profiles) else hashCurrentValue()
        }
        feedChar('}')
        frameTop = base
        reader.pos = afterObject
      }
      feedChar(']')
    }

    private fun hashModelsArrayCurrent(profiles: HashMap<String, Slice>) {
      if (skipWs() != '['.code) {
        hashCurrentValue()
        return
      }
      reader.beginArray()
      feedChar('[')
      var first = true
      while (reader.nextElement()) {
        if (!first) feedChar(',')
        first = false
        hashModelCurrent(profiles)
      }
      feedChar(']')
    }

    private fun hashModelCurrent(profiles: HashMap<String, Slice>) {
      if (skipWs() != '{'.code) {
        hashCurrentValue()
        return
      }
      val base = frameTop
      scanObjectIntoFrame()
      val top = frameTop
      val afterObject = reader.pos
      sortFrame(base, top)
      feedChar('{')
      for (i in base until top) {
        if (i > base) feedChar(',')
        feedKey(i)
        feedChar(':')
        reader.pos = vStart[i]
        if (keyEquals(i, "capabilities")) hashCapabilitiesCurrent(profiles) else hashCurrentValue()
      }
      feedChar('}')
      frameTop = base
      reader.pos = afterObject
    }

    private fun hashCapabilitiesCurrent(profiles: HashMap<String, Slice>) {
      if (skipWs() != '{'.code) {
        hashCurrentValue()
        return
      }
      val base = frameTop
      scanObjectIntoFrame()
      val rawTop = frameTop
      val afterObject = reader.pos
      var profileId: String? = null
      for (i in base until rawTop) {
        if (keyEquals(i, "optionProfileId")) {
          reader.pos = vStart[i]
          if (reader.isString()) profileId = reader.readString()
          break
        }
      }
      val keptTop =
        if (profileId == null) {
          rawTop
        } else {
          var write = base
          for (i in base until rawTop) {
            if (!keyEquals(i, "optionProfileId")) copyEntry(i, write++)
          }
          frameTop = write
          profiles[profileId]?.let { slice -> pushEntry(OPTION_DESCRIPTORS_KEY, 0, slice.start, slice.end) }
          frameTop
        }
      sortFrame(base, keptTop)
      feedChar('{')
      for (i in base until keptTop) {
        if (i > base) feedChar(',')
        feedKey(i)
        feedChar(':')
        reader.pos = vStart[i]
        hashCurrentValue()
      }
      feedChar('}')
      frameTop = base
      reader.pos = afterObject
    }
  }

  fun ofConfigJson(text: String, start: Int = 0, end: Int = text.length, compact: Boolean = false): String? =
    try {
      val hasher = Hasher(text, start, end)
      if (hasher.hashServerConfig(compact)) hasher.finish() else null
    } catch (_: WireFault) {
      null
    }

  fun canonicalJsonDigest(text: String, start: Int = 0, end: Int = text.length): String {
    val hasher = Hasher(text, start, end)
    hasher.hashCurrentValue()
    return hasher.finish()
  }
}
