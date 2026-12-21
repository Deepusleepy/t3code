package dev.deepu.fast.app.actions

import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.getValue
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.deepu.fast.core.ThreadRef
import dev.deepu.fast.core.actions.ActionPhase
import dev.deepu.fast.core.actions.ThreadCommand
import dev.deepu.fast.core.present.StopControl
import dev.deepu.fast.core.runtime.T3Core

/** What the composer says about force stop: the last result for this thread, and whether it can ask the host now. */
@Immutable
class ForceStopOffer(val note: String?, val ask: (() -> Unit)?, val dismiss: (() -> Unit)?)

@Composable
fun forceStopOffer(core: T3Core, ref: ThreadRef, stop: StopControl?): ForceStopOffer {
  val actions by core.actions.collectAsStateWithLifecycle()
  val facts by core.facts.collectAsStateWithLifecycle()
  val last = actions.actions.lastOrNull { it.ref == ref && it.command is ThreadCommand.ForceStop }
  val sending = last?.phase == ActionPhase.Sending
  val canAsk = stop?.unresponsive == true && !sending && facts[ref.environmentId]?.abilities?.forceStop == true
  return ForceStopOffer(
    note = last?.let(ActionWords::line),
    ask = if (canAsk) ({ core.perform(ref, ThreadCommand.ForceStop(stop.run)) }) else null,
    dismiss = if (last != null && !sending) ({ core.dismissAction(last.id) }) else null,
  )
}
