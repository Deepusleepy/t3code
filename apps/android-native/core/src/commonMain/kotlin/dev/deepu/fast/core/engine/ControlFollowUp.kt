package dev.deepu.fast.core.engine

import dev.deepu.fast.core.ThreadId
import dev.deepu.fast.core.domain.ThreadState
import dev.deepu.fast.core.outbox.OperationKind
import dev.deepu.fast.core.outbox.Receipt
import dev.deepu.fast.core.outbox.ReceiptStatus
import dev.deepu.fast.core.persist.OperationId

internal class ControlFollowUp(private val thread: ThreadId) {
  private sealed interface Verdict {
    data object RefusedByHost : Verdict

    class UnknownUntilCaughtUp(val pastCompletions: Long) : Verdict
  }

  private class Open(val kind: OperationKind.Control, val verdict: Verdict)

  private val open = LinkedHashMap<OperationId, Open>()

  var outcomes: Map<OperationId, ControlOutcome> = emptyMap()
    private set

  /**
   * Takes the outbox's newest receipts, with the thread [completions] catch-ups in. True when a
   * control's outcome just became unknown, so the thread must catch up once more to learn it.
   */
  fun receipts(receipts: Map<OperationId, Receipt>, completions: Long): Boolean {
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

  private fun isOpen(status: ReceiptStatus?): Boolean =
    status == ReceiptStatus.Uncertain || status == ReceiptStatus.Failed || status == ReceiptStatus.NotSent || status is ReceiptStatus.Rejected
}
