package dev.deepu.fast.core.domain

import kotlin.jvm.JvmInline

enum class OptInStream {
  Thread,
  Shell,
}

/** Whether the client may send a flag: lossless and supported forms ship now, partial ones wait for their native fill. */
enum class OptInSupport {
  Lossless,
  Supported,
  Partial,
}

/** A wire form the client can ask a host for, by the exact subscribe key that requests it. */
enum class OptIn(val wireKey: String, val stream: OptInStream, val support: OptInSupport) {
  ThreadCompletionMarker("requestCompletionMarker", OptInStream.Thread, OptInSupport.Supported),
  BoundedSnapshot("acceptBoundedSnapshot", OptInStream.Thread, OptInSupport.Supported),
  PrunedOffWindowMessages("acceptPrunedOffWindowMessages", OptInStream.Thread, OptInSupport.Supported),
  TextDeltas("acceptTextDeltas", OptInStream.Thread, OptInSupport.Supported),
  CompactTurnItems("acceptCompactTurnItems", OptInStream.Thread, OptInSupport.Lossless),
  DedupedBodies("acceptDedupedBodies", OptInStream.Thread, OptInSupport.Lossless),
  ThreadCompactIds("acceptCompactIds", OptInStream.Thread, OptInSupport.Lossless),
  CompactItemBodies("acceptCompactItemBodies", OptInStream.Thread, OptInSupport.Partial),
  DeferredWork("acceptDeferredWork", OptInStream.Thread, OptInSupport.Partial),
  DeferredTurns("acceptDeferredTurns", OptInStream.Thread, OptInSupport.Partial),
  HistoryGap("acceptHistoryGap", OptInStream.Thread, OptInSupport.Partial),
  ShellCompletionMarker("requestCompletionMarker", OptInStream.Shell, OptInSupport.Supported),
  ShellDeltas("acceptShellDeltas", OptInStream.Shell, OptInSupport.Supported),
  CompactShell("compactShell", OptInStream.Shell, OptInSupport.Lossless),
  ShellCompactIds("compactIds", OptInStream.Shell, OptInSupport.Lossless),
  OmitOlderSettled("omitOlderSettled", OptInStream.Shell, OptInSupport.Partial),
  OmitIdleSubagents("omitIdleSubagents", OptInStream.Shell, OptInSupport.Partial);

  val bit: Int
    get() = 1 shl ordinal
}

@JvmInline
value class OptInSet(val bits: Int) {
  operator fun contains(optIn: OptIn): Boolean = bits and optIn.bit != 0

  operator fun plus(optIn: OptIn): OptInSet = OptInSet(bits or optIn.bit)

  /** What the set becomes after a fault tied to [optIn] disables it for the session. */
  operator fun minus(optIn: OptIn): OptInSet = OptInSet(bits and optIn.bit.inv())

  fun of(stream: OptInStream): List<OptIn> = OptIn.entries.filter { it.stream == stream && it in this }

  companion object {
    val None = OptInSet(0)

    /** Every form whose native path has shipped. Partial forms are never sent from here. */
    val Shipped = OptInSet(OptIn.entries.filter { it.support != OptInSupport.Partial }.fold(0) { bits, optIn -> bits or optIn.bit })
  }
}

/** What a cached thread or shell was decoded from. A resume is valid only against the exact same basis. */
data class CacheBasis(
  val owner: Owner,
  val serverBuild: String,
  val migration: Int?,
  val representation: OptInSet,
  val schema: Int,
  val receivedAt: Timestamp,
)
