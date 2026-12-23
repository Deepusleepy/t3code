package dev.deepu.fast.core.engine

import dev.deepu.fast.core.ThreadId
import dev.deepu.fast.core.domain.DeltaTarget
import dev.deepu.fast.core.domain.OptInStream
import dev.deepu.fast.core.domain.Seq
import dev.deepu.fast.core.domain.ShellState
import dev.deepu.fast.core.domain.ShellStreamValue
import dev.deepu.fast.core.domain.ThreadState
import dev.deepu.fast.core.domain.ThreadStreamValue
import dev.deepu.fast.core.engine.blob.ModelBlobs
import dev.deepu.fast.core.reduce.Rejection
import dev.deepu.fast.core.reduce.ShellReducer
import dev.deepu.fast.core.reduce.ShellReduction
import dev.deepu.fast.core.reduce.ThreadReducer
import dev.deepu.fast.core.reduce.ThreadReduction
import dev.deepu.fast.core.wire.ShellStreamCodec
import dev.deepu.fast.core.wire.ThreadStreamCodec

internal class ThreadSpec(private val thread: ThreadId) : StreamSpec<ThreadState, ThreadStreamValue> {
  override val key = StreamKey.Thread(thread)
  override val stream = OptInStream.Thread
  override val tag = SubscribeWire.THREAD
  override val schema = ModelBlobs.FORMAT
  override val storesBase = true
  override val resumesAcrossBuilds = true

  override fun mayEndUnseen(state: ThreadState): Boolean = state.deps.subagents.any { it.status.isActive }

  override fun payload(after: Seq, optIns: OptInSet): String = SubscribeWire.thread(thread, after, optIns)

  override fun decoder(): ChunkDecoder<ThreadStreamValue> = Decoder(ThreadStreamCodec(thread))

  override fun classify(value: ThreadStreamValue): ValueKind =
    when (value) {
      is ThreadStreamValue.Snapshot -> ValueKind.Replacement
      ThreadStreamValue.Synchronized -> ValueKind.Marker
      else -> ValueKind.Delta
    }

  override fun isFastDelta(value: ThreadStreamValue): Boolean = value is ThreadStreamValue.TextDelta && !value.done && value.target != DeltaTarget.Plan

  override fun through(marker: ThreadStreamValue): Seq = Seq.None

  override fun reduce(state: ThreadState?, value: ThreadStreamValue): Reduced<ThreadState> =
    when (val reduction = ThreadReducer.reduce(state, value, thread)) {
      is ThreadReduction.Applied -> Reduced.Applied(reduction.state)
      ThreadReduction.Unchanged -> Reduced.Unchanged
      is ThreadReduction.Rejected -> {
        val reason = reduction.reason
        Reduced.Rejected(reason.toString(), reason.form, resync = reason is Rejection.DeltaMismatch || reason is Rejection.MissingBody)
      }
    }

  override fun cursor(state: ThreadState): Seq = state.cursor

  override fun withCursor(state: ThreadState, cursor: Seq): ThreadState = state.copy(cursor = cursor)

  override fun owns(state: ThreadState): Boolean = state.meta.id == thread

  override fun terminal(state: ThreadState): Boolean = state.isDeleted

  override fun markerExpected(info: ServerInfo): Boolean = info.threadMarker

  private class Decoder(private val codec: ThreadStreamCodec) : ChunkDecoder<ThreadStreamValue> {
    private var out: MutableList<ThreadStreamValue>? = null
    private val emit: (ThreadStreamValue) -> Unit = { value -> out!!.add(value) }

    override fun decode(text: String, start: Int, end: Int, out: MutableList<ThreadStreamValue>) {
      this.out = out
      try {
        codec.decodeValues(text, start, end, emit)
      } finally {
        this.out = null
      }
    }
  }
}

internal object ShellSpec : StreamSpec<ShellState, ShellStreamValue> {
  override val key = StreamKey.Shell
  override val stream = OptInStream.Shell
  override val tag = SubscribeWire.SHELL
  override val schema = ModelBlobs.FORMAT
  override val storesBase = true

  override fun payload(after: Seq, optIns: OptInSet): String = SubscribeWire.shell(after, optIns)

  override fun decoder(): ChunkDecoder<ShellStreamValue> = Decoder(ShellStreamCodec())

  override fun classify(value: ShellStreamValue): ValueKind =
    when (value) {
      is ShellStreamValue.Snapshot -> ValueKind.Replacement
      is ShellStreamValue.IdentityRefresh -> ValueKind.Enrichment
      is ShellStreamValue.Synchronized -> ValueKind.Marker
      ShellStreamValue.SnapshotRequired -> ValueKind.FreshRequired
      else -> ValueKind.Delta
    }

  override fun isFastDelta(value: ShellStreamValue): Boolean = false

  override fun through(marker: ShellStreamValue): Seq = (marker as ShellStreamValue.Synchronized).through

  override fun reduce(state: ShellState?, value: ShellStreamValue): Reduced<ShellState> =
    when (val reduction = ShellReducer.reduce(state, value)) {
      is ShellReduction.Applied -> Reduced.Applied(reduction.state)
      ShellReduction.Unchanged -> Reduced.Unchanged
      ShellReduction.SnapshotRequired -> Reduced.FreshRequired
    }

  override fun cursor(state: ShellState): Seq = state.cursor

  override fun withCursor(state: ShellState, cursor: Seq): ShellState = state.copy(cursor = cursor)

  override fun owns(state: ShellState): Boolean = true

  override fun terminal(state: ShellState): Boolean = false

  override fun markerExpected(info: ServerInfo): Boolean = info.shellMarker

  private class Decoder(private val codec: ShellStreamCodec) : ChunkDecoder<ShellStreamValue> {
    private var out: MutableList<ShellStreamValue>? = null
    private val emit: (ShellStreamValue) -> Unit = { value -> out!!.add(value) }

    override fun decode(text: String, start: Int, end: Int, out: MutableList<ShellStreamValue>) {
      this.out = out
      try {
        codec.decodeValues(text, start, end, emit)
      } finally {
        this.out = null
      }
    }
  }
}
