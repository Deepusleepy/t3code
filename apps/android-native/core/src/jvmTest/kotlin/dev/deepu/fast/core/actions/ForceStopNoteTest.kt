package dev.deepu.fast.core.actions

import dev.deepu.fast.core.EnvironmentId
import dev.deepu.fast.core.RunId
import dev.deepu.fast.core.ThreadId
import dev.deepu.fast.core.ThreadRef
import dev.deepu.fast.core.persist.OperationId
import dev.deepu.fast.core.present.ActionKind
import dev.deepu.fast.core.present.OperationModel
import dev.deepu.fast.core.present.OperationPhase
import dev.deepu.fast.core.present.StopControl
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class ForceStopNoteTest {
  private val ref = ThreadRef(EnvironmentId("env"), ThreadId("t1"))
  private val first = RunId("run-1")
  private val second = RunId("run-2")

  private fun stopped(run: RunId?, phase: ActionPhase = ActionPhase.Stopped(StopOutcome.Killed, 0)) =
    ActionState(ActionId("a-$run"), ref, ThreadCommand.ForceStop(run), "Thread", phase, "c-1", Effects(null, null))

  private fun model(vararg actions: ActionState) = ActionsModel(actions.toList(), emptyList())

  private fun live(run: RunId, unresponsive: Boolean = false, stopFailed: Boolean = false) =
    StopControl(
      run, null,
      if (stopFailed) OperationModel(OperationId("op"), ActionKind.Stop, OperationPhase.NotSent, null, null, null, canRetry = true, canDiscard = true, decision = null, attempt = 1) else null,
      unresponsive,
    )

  @Test
  fun aForceStopAboutAnEarlierTurnGivesWayToTheTurnRunningNow() {
    val old = stopped(first)
    assertEquals(old, model(old).forceStop(ref, null))
    assertNull(model(old).forceStop(ref, live(second)))
    assertNull(model(old).forceStop(ref, live(second, unresponsive = true)))
  }

  @Test
  fun aFinishedForceStopGivesWayWhenTheSameTurnStillIgnoresStopOrStopFailed() {
    val done = stopped(first)
    assertEquals(done, model(done).forceStop(ref, live(first)))
    assertNull(model(done).forceStop(ref, live(first, unresponsive = true)))
    assertNull(model(done).forceStop(ref, live(first, stopFailed = true)))
  }

  @Test
  fun aForceStopStillOutOrThatFailedIsShownForItsTurn() {
    val sending = stopped(first, ActionPhase.Sending)
    assertEquals(sending, model(sending).forceStop(ref, live(second, unresponsive = true)))
    val failed = stopped(first, ActionPhase.Failed(ActionFailure.Refused, "No run"))
    assertEquals(failed, model(failed).forceStop(ref, live(first, unresponsive = true)))
  }
}
