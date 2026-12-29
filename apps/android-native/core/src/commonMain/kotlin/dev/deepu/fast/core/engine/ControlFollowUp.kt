package dev.deepu.fast.core.engine

import dev.deepu.fast.core.auth.Grant
import dev.deepu.fast.core.ThreadId
import dev.deepu.fast.core.domain.ItemStatus
import dev.deepu.fast.core.domain.ThreadState
import dev.deepu.fast.core.domain.TurnItem
import dev.deepu.fast.core.outbox.ControlKey
import dev.deepu.fast.core.outbox.ControlResult
import dev.deepu.fast.core.outbox.OperationKind
import dev.deepu.fast.core.outbox.Receipt
import dev.deepu.fast.core.outbox.ReceiptStatus
import dev.deepu.fast.core.persist.OperationId
import dev.deepu.fast.core.present.OperationModel
import dev.deepu.fast.core.present.freesItsCard

internal sealed interface Holder {
  val operation: OperationId

  class Submitted(override val operation: OperationId) : Holder

  class Known(val receipt: Receipt, val kind: OperationKind.Control) : Holder {
    override val operation: OperationId
      get() = receipt.id
  }
}

internal enum class Tap {
  /** A new control. */
  Issue,

  /** Nothing: the key's control is in flight, may have landed with another choice, or landed. */
  Drop,

  /** The holder goes again, as the same operation. */
  Retry,

  /** A new control takes over from a holder that provably did not apply. */
  Replace,
}

internal class ControlFollowUp(private val thread: ThreadId, private val grant: Grant) {
  private sealed interface Verdict {
    data object RefusedByHost : Verdict

    class UnknownUntilCaughtUp(val pastCompletions: Long) : Verdict
  }

  private class Open(val kind: OperationKind.Control, val attempt: Long, val verdict: Verdict)

  private val open = LinkedHashMap<OperationId, Open>()
  private val submitted = HashMap<ControlKey, OperationId>()
  private var keyed: Map<ControlKey, Receipt> = emptyMap()
  private var hasStops = false

  var outcomes: Map<OperationId, ControlOutcome> = emptyMap()
    private set

  fun receipts(receipts: Map<OperationId, Receipt>, completions: Long): Boolean {
    submitted.values.removeAll { it in receipts }
    var nextKeyed: HashMap<ControlKey, Receipt>? = null
    hasStops = false
    for (receipt in receipts.values) {
      val kind = receipt.kind as? OperationKind.Control ?: continue
      val key = ControlKey.of(kind.command)
      if (receipt.thread != thread || (key.freedWhenSettled && isSettled(receipt))) continue
      if (key.on == ControlKey.On.Run || key.on == ControlKey.On.Background) hasStops = true
      (nextKeyed ?: HashMap<ControlKey, Receipt>().also { nextKeyed = it })[key] = receipt
    }
    keyed = nextKeyed ?: emptyMap()
    val each = open.entries.iterator()
    while (each.hasNext()) {
      val (operation, control) = each.next()
      val receipt = receipts[operation]
      if (receipt != null && isOpen(receipt.status) && receipt.attempt == control.attempt) continue
      each.remove()
      outcomes = outcomes - operation
    }
    var unknown = false
    for (receipt in receipts.values) {
      val kind = receipt.kind as? OperationKind.Control ?: continue
      if (receipt.thread != thread || receipt.id in open || !isOpen(receipt.status)) continue
      val refused = receipt.status is ReceiptStatus.Rejected
      open[receipt.id] = Open(kind, receipt.attempt, if (refused) Verdict.RefusedByHost else Verdict.UnknownUntilCaughtUp(completions))
      if (refused) continue
      outcomes = outcomes + (receipt.id to ControlOutcome.Checking)
      unknown = true
    }
    return unknown
  }

  fun resolve(state: ThreadState?, freshness: Freshness, completions: Long, superseded: (OperationId) -> Unit): Boolean {
    var moved = false
    for ((operation, control) in open) {
      val earlier = outcomes[operation]
      val verdict = control.verdict
      if (freshness != Freshness.Deleted && verdict is Verdict.UnknownUntilCaughtUp && completions <= verdict.pastCompletions) continue
      if (earlier == ControlOutcome.Superseded) continue
      val refusal = ThreadIntents.refusal(control.kind.command, control.kind.shown, state, freshness, grant)
      val outcome =
        when {
          refusal == null -> ControlOutcome.RetryOffered
          ThreadGate.over(refusal)?.endsWhatItActedOn == true -> ControlOutcome.Superseded
          else -> ControlOutcome.AwaitingHost
        }
      if (outcome == earlier) continue
      outcomes = outcomes + (operation to outcome)
      moved = true
      if (outcome == ControlOutcome.Superseded) superseded(operation)
    }
    return moved
  }

  fun retireStops(state: ThreadState, retire: (OperationId) -> Unit) {
    if (!hasStops) return
    for ((key, receipt) in keyed) {
      if (key.on != ControlKey.On.Run && key.on != ControlKey.On.Background) continue
      val run = state.runs[key.target] ?: continue
      if (key.on == ControlKey.On.Background) {
        if (run.status.isExecuting) retire(receipt.id)
        continue
      }
      if (run.status.isTerminal || (run.status.isExecuting && receipt.acceptedAt.isKnown && state.cursor > receipt.acceptedAt &&
          state.items.any { it is TurnItem.RunInterruptRequest && it.header.runId == run.id && it.header.status == ItemStatus.Cancelled })) {
        retire(receipt.id)
      }
    }
  }

  val isEmpty: Boolean
    get() = open.isEmpty() && !hasStops

  fun holder(key: ControlKey): Holder? {
    val known = keyed[key]
    submitted[key]?.let { if (known?.id != it) return Holder.Submitted(it) }
    known ?: return null
    return Holder.Known(known, known.kind as OperationKind.Control)
  }

  fun submitted(key: ControlKey, operation: OperationId) {
    submitted[key] = operation
  }

  fun answered(key: ControlKey, operation: OperationId, result: ControlResult?) {
    if (submitted[key] != operation) return
    when (result) {
      null, ControlResult.Gone -> submitted.remove(key)
      is ControlResult.Duplicate -> submitted[key] = result.holder
      is ControlResult.Stored -> Unit
    }
  }

  companion object {
    fun tap(holder: Holder?, seen: OperationModel?, same: Boolean): Tap {
      holder ?: return Tap.Issue
      if (holder !is Holder.Known || seen == null || seen.id != holder.operation) return Tap.Drop
      return when {
        same -> if (seen.canRetry) Tap.Retry else Tap.Drop
        seen.freesItsCard -> Tap.Replace
        else -> Tap.Drop
      }
    }
  }

  private fun isSettled(receipt: Receipt): Boolean = receipt.status == ReceiptStatus.Accepted || receipt.status is ReceiptStatus.Withheld || outcomes[receipt.id] == ControlOutcome.Superseded

  private fun isOpen(status: ReceiptStatus?): Boolean =
    status == ReceiptStatus.Uncertain || status == ReceiptStatus.Failed || status == ReceiptStatus.NotSent || status is ReceiptStatus.Rejected || status is ReceiptStatus.Held
}
