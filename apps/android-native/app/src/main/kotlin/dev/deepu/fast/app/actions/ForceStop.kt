package dev.deepu.fast.app.actions

import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import dev.deepu.fast.core.ThreadRef
import dev.deepu.fast.core.actions.ActionPhase
import dev.deepu.fast.core.actions.ThreadCommand
import dev.deepu.fast.core.present.StopControl
import dev.deepu.fast.core.runtime.T3Core

@Immutable
class ForceStopOffer(val note: String?, val ask: (() -> Unit)?, val dismiss: (() -> Unit)?)

private val NoForceStop = ForceStopOffer(null, null, null)

@Composable
fun forceStopOffer(core: T3Core, ref: ThreadRef, stop: StopControl?): ForceStopOffer {
  val actions by core.actions.collectAsState()
  val last = actions.actions.lastOrNull { it.ref == ref && it.command is ThreadCommand.ForceStop }
  val sending = last?.phase == ActionPhase.Sending
  val canAsk =
    if (stop?.unresponsive == true && !sending) {
      val facts by core.facts.collectAsState()
      facts[ref.environmentId]?.abilities?.forceStop == true
    } else {
      false
    }
  val note = last?.let(ActionWords::line)
  val dismissable = last?.id?.takeIf { !sending }
  if (note == null && !canAsk && dismissable == null) return NoForceStop
  val run = stop?.run
  return remember(core, ref, note, canAsk, run, dismissable) {
    ForceStopOffer(
      note = note,
      ask = if (canAsk) ({ core.perform(ref, ThreadCommand.ForceStop(run)) }) else null,
      dismiss = dismissable?.let { id -> { core.dismissAction(id) } },
    )
  }
}
