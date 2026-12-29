package dev.deepu.fast.core.actions

import dev.deepu.fast.core.EnvironmentId
import dev.deepu.fast.core.RunId
import dev.deepu.fast.core.present.Attention
import dev.deepu.fast.core.ThreadId
import dev.deepu.fast.core.ThreadRef
import dev.deepu.fast.core.domain.Timestamp
import dev.deepu.fast.core.persist.Blob
import dev.deepu.fast.core.persist.BlobFormatException
import dev.deepu.fast.core.persist.BlobReader
import dev.deepu.fast.core.persist.BlobWriter
import dev.deepu.fast.core.present.ChildAsk

/** One action under way, as user.db holds it until it ends. */
internal object KeptActions {
  private const val FORMAT = 2

  fun encode(state: ActionState): Blob {
    val work = checkNotNull(state.work)
    val w = BlobWriter(FORMAT)
    w.string(state.id.value)
    w.string(state.ref.environmentId.value)
    w.string(state.ref.threadId.value)
    w.command(state.command)
    w.nullable(state.title) { string(it) }
    w.list(work.steps) { step(it) }
    w.list(work.ids) { string(it) }
    w.long(work.at.epochMs)
    w.list(work.expects.reach) {
      bool(it.settled)
      bool(it.pinned)
      nullable(it.snoozedUntilMs) { until -> long(until) }
    }
    w.seen(work.expects.seen)
    w.nullable(work.expects.stamp) { stamp -> for (at in listOf(stamp.settledAt, stamp.unsettledAt, stamp.snoozedAt, stamp.pinnedAt, stamp.archivedAt)) long(at.epochMs) }
    w.nullable(work.undoes) { string(it.value) }
    return w.toBlob()
  }

  /** The action may have left before the process ended, so it counts as begun. */
  fun decode(blob: Blob): ActionState {
    val r = BlobReader(blob, FORMAT)
    val id = ActionId(r.string())
    val ref = ThreadRef(EnvironmentId(r.string()), ThreadId(r.string()))
    val command = r.command()
    val title = r.nullable { string() }
    val steps = r.list { step() }
    val ids = r.list { string() }
    if (steps.isEmpty() || steps.size != ids.size) throw BlobFormatException("an action needs one id for each step")
    val at = Timestamp(r.long())
    val reach = r.list { Placement(bool(), bool(), nullable { long() }) }
    val expects = Expects(reach, r.seen(), r.nullable { Stamp(time(), time(), time(), time(), time()) })
    val undoes = r.nullable { string() }?.let(::ActionId)
    r.end()
    val work = Work(steps, ids, at, expects, undoes)
    return ActionState(id, ref, command, title, ActionPhase.Sending, ids.first(), effectsOf(work, null), work, begun = true)
  }

  private fun BlobReader.time() = Timestamp(long())

  private fun BlobWriter.seen(seen: Seen) {
    long(seen.userMessageAt.epochMs)
    nullable(seen.run) { string(it) }
    int(seen.pace.ordinal)
    long(seen.endedAt.epochMs)
    bool(seen.failed)
    nullable(seen.request) { string(it) }
    bool(seen.needsUser)
    long(seen.needsUserAt.epochMs)
    int(seen.guestMessages)
    nullable(seen.childAsk) { int(it.ordinal) }
  }

  private fun BlobReader.seen(): Seen =
    Seen(time(), nullable { string() }, coded(Pace.entries), time(), bool(), nullable { string() }, bool(), time(), int(), nullable { coded(ChildAsk.entries) })

  private fun <T> BlobReader.coded(entries: List<T>): T = int().let { entries.getOrNull(it) ?: throw BlobFormatException("unknown code $it") }

  private fun BlobWriter.command(command: ThreadCommand) {
    when (command) {
      ThreadCommand.Settle -> int(0)
      ThreadCommand.Unsettle -> int(1)
      is ThreadCommand.Snooze -> {
        int(2)
        long(command.untilEpochMs)
      }
      ThreadCommand.Wake -> int(3)
      ThreadCommand.Pin -> int(4)
      ThreadCommand.Unpin -> int(5)
      ThreadCommand.MarkUnread -> int(6)
      is ThreadCommand.MarkSeen -> {
        int(10)
        nullable(command.result.run) { string(it.value) }
        long(command.result.at.epochMs)
        bool(command.result.failed)
        bool(command.bulk)
      }
      ThreadCommand.Archive -> int(7)
      ThreadCommand.Unarchive -> int(8)
      is ThreadCommand.Undo -> {
        int(9)
        command(command.of)
      }
      is ThreadCommand.Rename, ThreadCommand.Delete, is ThreadCommand.ForceStop, is ThreadCommand.RetrySetup -> error("$command is not kept")
    }
  }

  private fun BlobReader.command(): ThreadCommand =
    when (val code = int()) {
      0 -> ThreadCommand.Settle
      1 -> ThreadCommand.Unsettle
      2 -> ThreadCommand.Snooze(long())
      3 -> ThreadCommand.Wake
      4 -> ThreadCommand.Pin
      5 -> ThreadCommand.Unpin
      6 -> ThreadCommand.MarkUnread
      7 -> ThreadCommand.Archive
      8 -> ThreadCommand.Unarchive
      9 -> ThreadCommand.Undo(command())
      10 -> ThreadCommand.MarkSeen(Attention.Result(nullable { RunId(string()) }, time(), bool()), bool())
      else -> throw BlobFormatException("unknown command $code")
    }

  private fun BlobWriter.step(step: Step) {
    when (step) {
      is Step.Settle -> {
        int(0)
        long(step.settledAt.epochMs)
      }
      is Step.Unsettle -> {
        int(1)
        nullable(step.restored) { long(it.epochMs) }
      }
      is Step.Snooze -> {
        int(2)
        long(step.until.epochMs)
      }
      Step.Wake -> int(3)
      is Step.Pin -> {
        int(4)
        nullable(step.orderKey) { string(it) }
      }
      Step.Unpin -> int(5)
      is Step.Place -> {
        int(6)
        string(step.orderKey)
      }
      Step.MarkUnread -> int(7)
      is Step.Visit -> {
        int(8)
        long(step.visitedAt.epochMs)
      }
      Step.Archive -> int(9)
      Step.Unarchive -> int(10)
    }
  }

  private fun BlobReader.step(): Step =
    when (val code = int()) {
      0 -> Step.Settle(Timestamp(long()))
      1 -> Step.Unsettle(nullable { long() }?.let(::Timestamp))
      2 -> Step.Snooze(Timestamp(long()))
      3 -> Step.Wake
      4 -> Step.Pin(nullable { string() })
      5 -> Step.Unpin
      6 -> Step.Place(string())
      7 -> Step.MarkUnread
      8 -> Step.Visit(Timestamp(long()))
      9 -> Step.Archive
      10 -> Step.Unarchive
      else -> throw BlobFormatException("unknown step $code")
    }
}
