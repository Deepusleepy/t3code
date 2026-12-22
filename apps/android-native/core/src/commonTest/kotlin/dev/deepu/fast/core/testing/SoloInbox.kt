package dev.deepu.fast.core.testing

import dev.deepu.fast.core.EnvironmentId
import dev.deepu.fast.core.domain.ShellState
import dev.deepu.fast.core.engine.isUnsent
import dev.deepu.fast.core.outbox.Receipt
import dev.deepu.fast.core.present.AskFollower
import dev.deepu.fast.core.present.HostThreads
import dev.deepu.fast.core.present.Inbox
import dev.deepu.fast.core.present.RowPatch
import dev.deepu.fast.core.present.ThreadListPresenter
import dev.deepu.fast.core.present.ThreadListRow

/** The thread list of one connected host, looked at again on every [present]. */
internal class SoloInbox(env: EnvironmentId, label: String) {
  private val presenter = ThreadListPresenter(env, label)
  private val asks = AskFollower()
  private var inbox = Inbox.empty()

  val nextWakeAtMs: Long?
    get() = inbox.nextWakeAtMs

  fun present(state: ShellState?, receipts: List<Receipt>, nowMs: Long, patches: List<RowPatch> = emptyList()): List<ThreadListRow> {
    val unsent = receipts.mapNotNullTo(HashSet()) { receipt -> receipt.thread.value.takeIf { receipt.isUnsent } }
    inbox = inbox.next(listOf(HostThreads(presenter, state, unsent, patches, live = true, asks = asks)), nowMs)
    return inbox.model.rows
  }
}
