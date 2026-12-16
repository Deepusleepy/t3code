package dev.deepu.fast.core.engine

import dev.deepu.fast.core.ThreadId
import dev.deepu.fast.core.domain.ThreadState
import dev.deepu.fast.core.outbox.ControlCommand
import dev.deepu.fast.core.outbox.ControlKey
import dev.deepu.fast.core.outbox.ControlResult
import dev.deepu.fast.core.outbox.OperationKind
import dev.deepu.fast.core.outbox.Receipt
import dev.deepu.fast.core.outbox.ReceiptStatus
import dev.deepu.fast.core.outbox.RequestShown
import dev.deepu.fast.core.persist.OperationId

/** Who holds a control key of this thread, as far as its owner knows. */
internal sealed interface Holder {
  val operation: OperationId

  /** Passed to the outbox and not in any receipts update yet. */
  class Submitted(override val operation: OperationId) : Holder

  class Known(val receipt: Receipt, val kind: OperationKind.Control, val outcome: ControlOutcome?) : Holder {
    override val operation: OperationId
      get() = receipt.id
  }
}

/** What a tap on a request or a stop does, given who holds its key. */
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

internal class ControlFollowUp(private val thread: ThreadId) {
  private sealed interface Verdict {
    data object RefusedByHost : Verdict

    class UnknownUntilCaughtUp(val pastCompletions: Long) : Verdict
  }

  private class Open(val kind: OperationKind.Control, val verdict: Verdict)

  private val open = LinkedHashMap<OperationId, Open>()
  private val submitted = HashMap<ControlKey, OperationId>()
  private var keyed: Map<ControlKey, Receipt> = emptyMap()

  var outcomes: Map<OperationId, ControlOutcome> = emptyMap()
    private set

  /**
   * Takes the outbox's newest receipts, with the thread [completions] catch-ups in. True when a
   * control's outcome just became unknown, so the thread must catch up once more to learn it.
   */
  fun receipts(receipts: Map<OperationId, Receipt>, completions: Long): Boolean {
    submitted.values.removeAll { it in receipts }
    var nextKeyed: HashMap<ControlKey, Receipt>? = null
    for (receipt in receipts.values) {
      val kind = receipt.kind as? OperationKind.Control ?: continue
      if (receipt.thread == thread) (nextKeyed ?: HashMap<ControlKey, Receipt>().also { nextKeyed = it })[ControlKey.of(kind.command)] = receipt
    }
    keyed = nextKeyed ?: emptyMap()
    val each = open.keys.iterator()
    while (each.hasNext()) {
      val operation = each.next()
      if (isOpen(receipts[operation]?.status)) continue
      each.remove()
      outcomes = outcomes - operation
    }
    var unknown = false
    for (receipt in receipts.values) {
      val kind = receipt.kind as? OperationKind.Control ?: continue
      if (receipt.thread != thread || receipt.id in open || !isOpen(receipt.status)) continue
      val refused = receipt.status is ReceiptStatus.Rejected
      open[receipt.id] = Open(kind, if (refused) Verdict.RefusedByHost else Verdict.UnknownUntilCaughtUp(completions))
      if (refused) continue
      outcomes = outcomes + (receipt.id to ControlOutcome.Checking)
      unknown = true
    }
    return unknown
  }

  /**
   * [state] is current after [completions] catch-ups. Each open control the thread has caught up on
   * since is offered again while what the user acted on still stands; otherwise it is over for good
   * and [superseded] hears of it. True when an outcome changed.
   */
  fun resolve(state: ThreadState?, completions: Long, superseded: (OperationId) -> Unit): Boolean {
    var moved = false
    for ((operation, control) in open) {
      val earlier = outcomes[operation]
      val verdict = control.verdict
      if (verdict is Verdict.UnknownUntilCaughtUp && completions <= verdict.pastCompletions) continue
      if (earlier == ControlOutcome.Superseded) continue
      val outcome = if (ThreadIntents.refusal(control.kind.command, control.kind.shown, state, Freshness.Current) == null) ControlOutcome.RetryOffered else ControlOutcome.Superseded
      if (outcome == earlier) continue
      outcomes = outcomes + (operation to outcome)
      moved = true
      if (outcome == ControlOutcome.Superseded) superseded(operation)
    }
    return moved
  }

  val isEmpty: Boolean
    get() = open.isEmpty()

  fun holder(key: ControlKey): Holder? {
    val known = keyed[key]
    submitted[key]?.let { if (known?.id != it) return Holder.Submitted(it) }
    known ?: return null
    return Holder.Known(known, known.kind as OperationKind.Control, outcomes[known.id])
  }

  /** [operation] went to the outbox for [key]. It holds the key until a receipts update names it or the outbox answers otherwise. */
  fun submitted(key: ControlKey, operation: OperationId) {
    submitted[key] = operation
  }

  /** The outbox answered the submission of [operation]: null when it failed. */
  fun answered(key: ControlKey, operation: OperationId, result: ControlResult?) {
    if (submitted[key] != operation) return
    when (result) {
      null, ControlResult.Gone -> submitted.remove(key)
      is ControlResult.Duplicate -> submitted[key] = result.holder
      is ControlResult.Stored -> Unit
    }
  }

  companion object {
    fun tap(holder: Holder?, command: ControlCommand, shown: RequestShown?): Tap {
      if (holder == null) return Tap.Issue
      if (holder !is Holder.Known) return Tap.Drop
      val same = holder.kind.command == command && holder.kind.shown == shown
      val status = holder.receipt.status
      return when {
        status == ReceiptStatus.Sending || status == ReceiptStatus.Accepted -> Tap.Drop
        holder.outcome == ControlOutcome.Superseded || status is ReceiptStatus.Withheld -> if (same) Tap.Drop else Tap.Replace
        status == ReceiptStatus.NotSent || status is ReceiptStatus.Rejected -> if (same) Tap.Retry else Tap.Replace
        holder.outcome == ControlOutcome.Checking -> Tap.Drop
        status == ReceiptStatus.Uncertain || status == ReceiptStatus.Failed -> if (same) Tap.Retry else Tap.Drop
        else -> Tap.Drop
      }
    }
  }

  private fun isOpen(status: ReceiptStatus?): Boolean =
    status == ReceiptStatus.Uncertain || status == ReceiptStatus.Failed || status == ReceiptStatus.NotSent || status is ReceiptStatus.Rejected
}
