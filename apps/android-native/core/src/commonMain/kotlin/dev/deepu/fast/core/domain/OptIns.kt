package dev.deepu.fast.core.domain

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
  CompactItemBodies("acceptCompactItemBodies", OptInStream.Thread, OptInSupport.Supported),
  DeferredWork("acceptDeferredWork", OptInStream.Thread, OptInSupport.Partial),
  DeferredTurns("acceptDeferredTurns", OptInStream.Thread, OptInSupport.Partial),
  HistoryGap("acceptHistoryGap", OptInStream.Thread, OptInSupport.Partial),
  ShellCompletionMarker("requestCompletionMarker", OptInStream.Shell, OptInSupport.Supported),
  ShellDeltas("acceptShellDeltas", OptInStream.Shell, OptInSupport.Supported),
  CompactShell("compactShell", OptInStream.Shell, OptInSupport.Lossless),
  ShellCompactIds("compactIds", OptInStream.Shell, OptInSupport.Lossless),
  OmitOlderSettled("omitOlderSettled", OptInStream.Shell, OptInSupport.Supported),
  OmitIdleSubagents("omitIdleSubagents", OptInStream.Shell, OptInSupport.Supported);

  val bit: Int
    get() = 1 shl ordinal
}
