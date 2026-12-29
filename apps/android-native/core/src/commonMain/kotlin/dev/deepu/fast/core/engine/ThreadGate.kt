package dev.deepu.fast.core.engine

import dev.deepu.fast.core.auth.Grant
import dev.deepu.fast.core.RunId
import dev.deepu.fast.core.domain.RequestStatus
import dev.deepu.fast.core.domain.ResponseCapability
import dev.deepu.fast.core.outbox.Departure
import dev.deepu.fast.core.outbox.GateAnswer
import dev.deepu.fast.core.outbox.OverReason
import dev.deepu.fast.core.outbox.WaitReason
import dev.deepu.fast.core.present.Refusal

internal object ThreadGate {
  private val NOT_CURRENT = GateAnswer.Wait(WaitReason.ThreadNotCurrent)
  private val DENIED = GateAnswer.Wait(WaitReason.AccessDenied)
  private val TARGET_RUN_ENDED = GateAnswer.Over(OverReason.TargetRunEnded)
  private val TARGET_THREAD_GONE = GateAnswer.Over(OverReason.TargetThreadGone)
  private val WOULD_START_PAUSED = GateAnswer.Wait(WaitReason.WouldStartPaused)

  fun visit(view: ThreadView?, session: Long): Boolean =
    view != null && view.source == ViewSource.Live && view.freshness == Freshness.Current && view.currentOn == session

  fun answer(view: ThreadView?, departure: Departure, session: Long, grant: Grant): GateAnswer =
    when (departure) {
      is Departure.Message -> message(view, departure, session)
      is Departure.Control -> control(view, departure, session, grant)
    }

  private fun message(view: ThreadView?, departure: Departure.Message, session: Long): GateAnswer {
    val run = departure.run
    if (run != null) intoRun(view, run, session).let { if (it != GateAnswer.Go) return it }
    if (departure.steer && view?.state?.requests?.any { it.status == RequestStatus.Pending && it.capability is ResponseCapability.Live } == true) return GateAnswer.Over(OverReason.RequestChanged)
    val seen = departure.pausedSeen ?: return GateAnswer.Go
    if (view?.freshness == Freshness.Forbidden || view?.freshness == Freshness.Deleted) return GateAnswer.Go
    val gaveUp = view?.freshness is Freshness.Failed
    val state = view?.state ?: return if (gaveUp) GateAnswer.Go else NOT_CURRENT
    if (!gaveUp && !visit(view, session) && (seen.isNotEmpty() || state.runs.any { it.queueHeld })) return NOT_CURRENT
    return if (state.runs.any { it.queueHeld && it.id !in seen }) WOULD_START_PAUSED else GateAnswer.Go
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

  private fun control(view: ThreadView?, departure: Departure.Control, session: Long, grant: Grant): GateAnswer {
    if (view == null) return NOT_CURRENT
    val state = view.state.takeIf { view.source == ViewSource.Live }
    val refusal = ThreadIntents.refusal(departure.command, departure.shown, state, view.freshness, grant) ?: if (view.currentOn == session) null else Refusal.NotCurrent
    return refusal?.let(::refused) ?: GateAnswer.Go
  }

  private fun refused(refusal: Refusal): GateAnswer =
    when (refusal) {
      Refusal.Offline, Refusal.NotCurrent -> NOT_CURRENT
      Refusal.Forbidden -> DENIED
      else -> GateAnswer.Over(checkNotNull(over(refusal)) { "$refusal is the runtime's to give, never a thread's" })
    }

  fun over(refusal: Refusal): OverReason? =
    when (refusal) {
      Refusal.ThreadDeleted -> OverReason.ThreadDeleted
      Refusal.RunEnded -> OverReason.RunEnded
      Refusal.RunNotExecuting -> OverReason.RunNotExecuting
      Refusal.UnknownRequest -> OverReason.UnknownRequest
      Refusal.RequestClosed -> OverReason.RequestClosed
      Refusal.RequestChanged -> OverReason.RequestChanged
      Refusal.PromptNotShown -> OverReason.PromptNotShown
      Refusal.NotAnswerable -> OverReason.NotAnswerable
      Refusal.NothingHeld -> OverReason.NothingHeld
      Refusal.NotQueued -> OverReason.NotQueued
      Refusal.AgentBusy -> OverReason.AgentBusy
      Refusal.Offline, Refusal.NotCurrent, Refusal.Forbidden, Refusal.Unpaired, Refusal.StaleDraft, Refusal.Storage, Refusal.EarlierAnswer -> null
    }
}
