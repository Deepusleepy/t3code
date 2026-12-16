package dev.deepu.fast.core.engine

import dev.deepu.fast.core.RunId
import dev.deepu.fast.core.outbox.Departure
import dev.deepu.fast.core.outbox.GateAnswer
import dev.deepu.fast.core.outbox.OverReason
import dev.deepu.fast.core.outbox.WaitReason

/**
 * What one published view of a thread lets leave on a session. A view carries its state, its
 * freshness and the session it is current on in one value, so an answer never mixes two moments.
 * Only a view current on the asked session lets anything that depends on the thread go. What a view
 * shows ended stays ended however old the view is. A denial of access ends nothing.
 */
internal object ThreadGate {
  private val NOT_CURRENT = GateAnswer.Wait(WaitReason.ThreadNotCurrent)
  private val DENIED = GateAnswer.Wait(WaitReason.AccessDenied)
  private val TARGET_RUN_ENDED = GateAnswer.Over(OverReason.TargetRunEnded)
  private val TARGET_THREAD_GONE = GateAnswer.Over(OverReason.TargetThreadGone)

  /** A visit leaves only from a live view that is current on [session]. */
  fun visit(view: ThreadView?, session: Long): Boolean =
    view != null && view.source == ViewSource.Live && view.freshness == Freshness.Current && view.currentOn == session

  fun answer(view: ThreadView?, departure: Departure, session: Long): GateAnswer =
    when (departure) {
      is Departure.Message -> if (departure.run == null) GateAnswer.Go else intoRun(view, departure.run, session)
      is Departure.Control -> control(view, departure, session)
    }

  private fun intoRun(view: ThreadView?, run: RunId, session: Long): GateAnswer {
    if (view == null) return NOT_CURRENT
    if (view.freshness == Freshness.Forbidden) return DENIED
    val state = view.state.takeIf { view.source == ViewSource.Live }
    if (view.freshness == Freshness.Deleted || state?.isDeleted == true) return TARGET_THREAD_GONE
    val status = state?.runs?.get(run.value)?.status
    return when {
      status != null && !status.isActive -> TARGET_RUN_ENDED
      session == Subscription.NO_SESSION || view.currentOn != session -> NOT_CURRENT
      status == null -> TARGET_RUN_ENDED
      else -> GateAnswer.Go
    }
  }

  private fun control(view: ThreadView?, departure: Departure.Control, session: Long): GateAnswer {
    if (view == null) return NOT_CURRENT
    val state = view.state.takeIf { view.source == ViewSource.Live }
    val refusal = ThreadIntents.refusal(departure.command, departure.shown, state, view.freshness) ?: if (view.currentOn == session) null else IntentRefusal.NotCurrent
    return when (refusal) {
      null -> GateAnswer.Go
      IntentRefusal.NotCurrent -> NOT_CURRENT
      IntentRefusal.UnknownOperation -> error("a control is refused for its thread, never for an unknown operation")
      IntentRefusal.Forbidden -> DENIED
      IntentRefusal.ThreadDeleted -> GateAnswer.Over(OverReason.ThreadDeleted)
      IntentRefusal.RunEnded -> GateAnswer.Over(OverReason.RunEnded)
      IntentRefusal.RunNotExecuting -> GateAnswer.Over(OverReason.RunNotExecuting)
      IntentRefusal.UnknownRequest -> GateAnswer.Over(OverReason.UnknownRequest)
      IntentRefusal.RequestClosed -> GateAnswer.Over(OverReason.RequestClosed)
      IntentRefusal.RequestChanged -> GateAnswer.Over(OverReason.RequestChanged)
      IntentRefusal.PromptNotShown -> GateAnswer.Over(OverReason.PromptNotShown)
      IntentRefusal.NotAnswerable -> GateAnswer.Over(OverReason.NotAnswerable)
    }
  }
}
