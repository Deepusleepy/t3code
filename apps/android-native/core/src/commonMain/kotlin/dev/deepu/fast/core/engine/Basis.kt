package dev.deepu.fast.core.engine

import dev.deepu.fast.core.Owner
import dev.deepu.fast.core.domain.OptIn
import dev.deepu.fast.core.domain.OptInStream
import dev.deepu.fast.core.domain.OptInSupport
import dev.deepu.fast.core.lane.wire.HostConfig
import kotlin.concurrent.atomics.AtomicReference
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import kotlin.jvm.JvmInline
import kotlinx.coroutines.Deferred

/** The wire forms one subscribe asked for. Two states are the same representation only when these are equal. */
@JvmInline
value class OptInSet(val bits: Int) {
  operator fun contains(flag: OptIn): Boolean = bits and flag.bit != 0

  operator fun plus(flag: OptIn): OptInSet = OptInSet(bits or flag.bit)

  inline fun forEach(action: (OptIn) -> Unit) {
    for (flag in OptIn.entries) if (bits and flag.bit != 0) action(flag)
  }

  companion object {
    val None = OptInSet(0)

    /** Every form of [stream] whose native path has shipped. Partial forms wait for their fill. */
    fun shipped(stream: OptInStream): OptInSet {
      var bits = 0
      for (flag in OptIn.entries) if (flag.stream == stream && flag.support != OptInSupport.Partial) bits = bits or flag.bit
      return OptInSet(bits)
    }
  }
}

/**
 * Which forms the engine still asks for, and how often each has faulted. Counts and switches belong
 * to one server build: reconnecting to the same build keeps them, so a form that keeps faulting
 * stays off, and a host that comes back as another build gets every form again. It is shared by
 * every stream of the engine, so one bad form cannot fault thread after thread.
 */
@kotlin.OptIn(ExperimentalAtomicApi::class)
class FormLedger(private val faultsBeforeDisable: Int = 2) {
  private class Forms(val build: String?, val faults: IntArray, val disabled: Int)

  private val forms = AtomicReference(Forms(null, IntArray(OptIn.entries.size), 0))

  fun requested(stream: OptInStream): OptInSet {
    var bits = OptInSet.shipped(stream).bits and forms.load().disabled.inv()
    if (stream == OptInStream.Shell && bits and OptIn.OmitIdleSubagents.bit == 0) bits = bits and OptIn.OmitOlderSettled.bit.inv()
    return OptInSet(bits)
  }

  /** The build the current session reported. A different one than before forgets every count and switch. */
  fun host(build: String) {
    while (true) {
      val current = forms.load()
      if (current.build == build) return
      val next = if (current.build == null) Forms(build, current.faults, current.disabled) else Forms(build, IntArray(OptIn.entries.size), 0)
      if (forms.compareAndSet(current, next)) return
    }
  }

  /** Counts one fault of [form]. True when this one switched the form off. */
  fun fault(form: OptIn): Boolean {
    while (true) {
      val current = forms.load()
      if (current.disabled and form.bit != 0) return false
      val faults = current.faults.copyOf()
      val disable = ++faults[form.ordinal] >= faultsBeforeDisable
      if (forms.compareAndSet(current, Forms(current.build, faults, if (disable) current.disabled or form.bit else current.disabled))) return disable
    }
  }
}

/** What a host says about itself, asked once per socket. */
data class ServerInfo(val build: String, val migration: Int?, val threadMarker: Boolean, val shellMarker: Boolean, val ackWindow: Int?) {
  /** The same reply read for host facts, or why it could not be. Set once, before the info is published. */
  internal var config: Result<HostConfig>? = null
  internal val identity = SessionIdentity()
  internal var environmentId: String? = null

  /** The digest of exactly [config]'s facts. Null when the host sent none or its facts were unreadable. */
  internal var digest: String? = null
  internal var pendingDigest: Deferred<String?>? = null

  /** The host confirmed the facts held for [digest] instead of resending them. */
  internal var unchanged: Boolean = false
  internal var delta: ConfigDelta? = null
  internal var stamps: Map<String, ProviderCheckStamp>? = null
}

/**
 * Everything a stored or resident state depends on besides its cursor. [receivedAtMs] is the local
 * clock at the last authoritative replacement; snapshots carry no server time.
 */
data class CacheBasis(
  val owner: Owner,
  val serverBuild: String,
  val migration: Int?,
  val representation: OptInSet,
  val schema: Int,
  val receivedAtMs: Long,
  val eventLogId: String? = null,
) {
  /** Null when a state on this basis may take replay asked for with [requested]. Server identity is checked apart, once it is known; the host's log decides whether replay is still possible. */
  fun mismatch(owner: Owner, requested: OptInSet, schema: Int): BaseMismatch? =
    when {
      this.owner != owner -> BaseMismatch.Owner
      this.schema != schema -> BaseMismatch.Schema
      representation != requested -> BaseMismatch.Representation
      else -> null
    }

  fun mismatch(info: ServerInfo): BaseMismatch? = if (serverBuild != info.build || migration != info.migration) BaseMismatch.ServerIdentity else null
}

/** Why replay could not be applied to a base. Each one aborts the attempt and asks fresh. */
enum class BaseMismatch {
  Absent,
  Unreadable,

  Resource,
  Owner,
  Schema,
  Representation,
  Sequence,
  EventLog,
  ServerIdentity,
}
