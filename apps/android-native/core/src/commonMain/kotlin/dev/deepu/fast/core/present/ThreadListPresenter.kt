package dev.deepu.fast.core.present

import dev.deepu.fast.core.EnvironmentId
import dev.deepu.fast.core.ProjectId
import dev.deepu.fast.core.ThreadId
import dev.deepu.fast.core.ThreadRef
import dev.deepu.fast.core.domain.RequestKind
import dev.deepu.fast.core.domain.RunStatus
import dev.deepu.fast.core.domain.Seq
import dev.deepu.fast.core.domain.SettledOverride
import dev.deepu.fast.core.domain.ShellState
import dev.deepu.fast.core.domain.ThreadSummary
import dev.deepu.fast.core.domain.Timestamp
import dev.deepu.fast.core.outbox.OperationKind
import dev.deepu.fast.core.outbox.Receipt
import dev.deepu.fast.core.outbox.ReceiptStatus
import dev.deepu.fast.core.present.derive.msOrNull

internal class ThreadListPresenter(private val environment: EnvironmentId, private val environmentLabel: String?) {
  private class Held(val summary: ThreadSummary?, val projectTitle: String, val unsent: Boolean, val woke: Boolean, val patches: List<RowPatch>?, val row: ThreadListRow, val ask: ChildAsk? = null)

  private var held = HashMap<String, Held>()
  private var rows: List<ThreadListRow> = emptyList()
  private var lastState: ShellState? = null
  private var asks: ChildAsks = ChildAsks.Empty
  private var lastReceiptsEmpty = true
  private var lastPatches: List<RowPatch> = emptyList()
  private var lastPatched: Map<String, List<RowPatch>>? = null
  private var presentedOnce = false

  var nextFlipAtMs: Long? = null
    private set

  fun present(state: ShellState?, receipts: Collection<Receipt>, nowMs: Long, patches: List<RowPatch> = emptyList(), asks: ChildAsks = ChildAsks.of(state?.threads)): List<ThreadListRow> {
    this.asks = asks
    val flipDue = nextFlipAtMs?.let { nowMs >= it } == true
    val sameBase = presentedOnce && state === lastState && receipts.isEmpty() && lastReceiptsEmpty && !flipDue
    if (sameBase && (patches === lastPatches || patches == lastPatches)) return rows
    val cursor = state?.cursor ?: Seq.None
    val patched = byThread(patches, cursor)
    if (sameBase) {
      lastPatches = if (patches.isEmpty()) emptyList() else patches.toList()
      if (patched == lastPatched) return rows
      return applyPatchDelta(state, nowMs, lastPatched, patched)
    }
    val unsent =
      if (receipts.isEmpty()) emptySet()
      else HashSet<String>(receipts.size * 2).also { set -> for (receipt in receipts) if (isUnsent(receipt)) set.add(receipt.thread.value) }
    val next = HashMap<String, Held>(maxOf(16, (state?.threads?.size ?: 0) * 2))
    var changed = false
    var flip: Long? = null
    state?.threads?.forEach { summary ->
      if (!isListed(summary)) return@forEach
      val id = summary.id.value
      val mine = patched?.get(id)
      if (mine != null && hasHide(mine)) return@forEach
      val projectTitle = state.projects[summary.projectId.value]?.title.orEmpty()
      val snoozedUntil = summary.snoozedUntil.msOrNull()
      if (snoozedUntil != null && snoozedUntil > nowMs && !isIndefiniteSnooze(snoozedUntil) && (flip == null || snoozedUntil < flip!!)) flip = snoozedUntil
      val woke = snoozedUntil != null && snoozedUntil <= nowMs
      val isUnsent = id in unsent
      val ask = asks.of(summary.id)
      val prior = held[id]
      val keep = prior != null && (prior.summary === summary || prior.summary == summary) && prior.projectTitle == projectTitle && prior.unsent == isUnsent && prior.woke == woke && prior.patches == mine && prior.ask == ask
      next[id] = if (keep) prior!! else Held(summary, projectTitle, isUnsent, woke, mine, row(summary, projectTitle, isUnsent, nowMs, ask).patchedBy(mine), ask).also { changed = true }
    }
    patched?.forEach { (id, mine) ->
      if (id in next || hasHide(mine)) return@forEach
      val summary = mine.firstNotNullOfOrNull { (it.effect as? RowEffect.Show)?.summary } ?: return@forEach
      val projectTitle = state?.projects?.get(summary.projectId.value)?.title.orEmpty()
      val prior = held[id]
      val keep = prior != null && prior.summary === summary && prior.projectTitle == projectTitle && prior.patches == mine
      next[id] = if (keep) prior!! else Held(summary, projectTitle, false, false, mine, row(summary, projectTitle, false, nowMs).patchedBy(mine)).also { changed = true }
    }
    for (id in unsent) {
      if (id in next) continue
      val prior = held[id]
      next[id] = if (prior != null && prior.summary == null) prior else Held(null, "", true, false, null, unsentOnly(ThreadId(id))).also { changed = true }
    }
    nextFlipAtMs = flip
    presentedOnce = true
    lastState = state
    lastReceiptsEmpty = receipts.isEmpty()
    lastPatches = if (patches.isEmpty()) emptyList() else patches.toList()
    lastPatched = patched
    if (!changed && next.size == held.size) return rows
    val prior = held
    held = next
    val sorted = ArrayList<ThreadListRow>(next.size)
    for (entry in next.values) sorted.add(entry.row)
    sorted.sortWith(ORDER)
    if (sorted.size == rows.size && sorted.indices.all { sorted[it] == rows[it] } && prior.size == next.size) return rows
    rows = sorted
    return sorted
  }

  private fun applyPatchDelta(
    state: ShellState?,
    nowMs: Long,
    oldPatched: Map<String, List<RowPatch>>?,
    newPatched: Map<String, List<RowPatch>>?,
  ): List<ThreadListRow> {
    var changed = false
    val affected = HashSet<String>((oldPatched?.size ?: 0) + (newPatched?.size ?: 0) + 4)
    oldPatched?.keys?.let(affected::addAll)
    newPatched?.keys?.let(affected::addAll)
    val removed = HashSet<String>()
    val replaced = HashMap<String, ThreadListRow>()
    val inserted = ArrayList<ThreadListRow>()
    for (id in affected) {
      val mine = newPatched?.get(id)
      val prior = held[id]
      val summary = state?.threads?.get(id)?.takeIf(::isListed)
      val nextEntry: Held? =
        when {
          mine != null && hasHide(mine) -> null
          summary != null -> {
            val projectTitle = state.projects[summary.projectId.value]?.title.orEmpty()
            val snoozedUntil = summary.snoozedUntil.msOrNull()
            if (snoozedUntil != null && snoozedUntil > nowMs && !isIndefiniteSnooze(snoozedUntil) && (nextFlipAtMs == null || snoozedUntil < nextFlipAtMs!!)) nextFlipAtMs = snoozedUntil
            val woke = snoozedUntil != null && snoozedUntil <= nowMs
            val ask = asks.of(summary.id)
            if (prior != null && prior.summary === summary && prior.projectTitle == projectTitle && !prior.unsent && prior.woke == woke && prior.ask == ask) {
              if (prior.patches == mine) prior
              else Held(summary, projectTitle, false, woke, mine, prior.row.repatched(summary.title, mine), ask)
            } else {
              Held(summary, projectTitle, false, woke, mine, row(summary, projectTitle, false, nowMs, ask).patchedBy(mine), ask)
            }
          }
          mine != null -> {
            val show = mine.firstNotNullOfOrNull { (it.effect as? RowEffect.Show)?.summary }
            if (show == null) null
            else {
              val projectTitle = state?.projects?.get(show.projectId.value)?.title.orEmpty()
              if (prior != null && prior.summary === show && prior.projectTitle == projectTitle && prior.patches == mine) prior
              else Held(show, projectTitle, false, false, mine, row(show, projectTitle, false, nowMs).patchedBy(mine))
            }
          }
          else -> null
        }
      if (nextEntry === prior) continue
      changed = true
      if (nextEntry == null) {
        held.remove(id)
        if (prior != null) removed.add(id)
      } else {
        held[id] = nextEntry
        if (prior == null) inserted.add(nextEntry.row)
        else if (prior.row.section == nextEntry.row.section && prior.row.sortKey == nextEntry.row.sortKey) replaced[id] = nextEntry.row
        else {
          removed.add(id)
          inserted.add(nextEntry.row)
        }
      }
    }
    lastPatched = newPatched
    if (!changed) return rows
    val hasRemoved = removed.isNotEmpty()
    val hasReplaced = replaced.isNotEmpty()
    val nextRows = ArrayList<ThreadListRow>(rows.size - removed.size + inserted.size)
    if (!hasRemoved && !hasReplaced) {
      nextRows.addAll(rows)
    } else {
      for (existing in rows) {
        val id = existing.ref.threadId.value
        if (hasRemoved && id in removed) continue
        nextRows.add(if (hasReplaced) replaced[id] ?: existing else existing)
      }
    }
    for (row in inserted) {
      val pos = nextRows.binarySearch(row, ORDER)
      nextRows.add(if (pos >= 0) pos else -(pos + 1), row)
    }
    rows = nextRows
    return nextRows
  }

  private fun hasHide(mine: List<RowPatch>): Boolean {
    for (patch in mine) if (patch.effect === RowEffect.Hide) return true
    return false
  }

  fun rowOf(summary: ThreadSummary, projectTitle: String, nowMs: Long): ThreadListRow = row(summary, projectTitle, false, nowMs, null)

  private fun byThread(patches: List<RowPatch>, cursor: Seq): Map<String, List<RowPatch>>? {
    if (patches.isEmpty()) return null
    var out: HashMap<String, List<RowPatch>>? = null
    for (patch in patches) {
      if (!patch.shownAt(cursor)) continue
      val map = out ?: HashMap<String, List<RowPatch>>().also { out = it }
      map[patch.thread.value] = map[patch.thread.value].orEmpty() + patch
    }
    return out
  }

  private fun ThreadListRow.patchedBy(mine: List<RowPatch>?): ThreadListRow {
    if (mine == null) return this
    val title = mine.lastOrNull { it.effect is RowEffect.Title }?.let { (it.effect as RowEffect.Title).title } ?: title
    return copy(title = title, pending = mine.any { !it.accepted })
  }

  private fun ThreadListRow.repatched(baseTitle: String?, mine: List<RowPatch>?): ThreadListRow {
    if (mine == null) return if (title == baseTitle && !pending) this else copy(title = baseTitle, pending = false)
    val nextTitle = mine.lastOrNull { it.effect is RowEffect.Title }?.let { (it.effect as RowEffect.Title).title } ?: baseTitle
    val nextPending = mine.any { !it.accepted }
    return if (title == nextTitle && pending == nextPending) this else copy(title = nextTitle, pending = nextPending)
  }

  private fun isUnsent(receipt: Receipt): Boolean =
    receipt.kind is OperationKind.Message && receipt.status != ReceiptStatus.Echoed && receipt.status != ReceiptStatus.Accepted

  private fun unsentOnly(thread: ThreadId): ThreadListRow =
    ThreadListRow(
      ref = ThreadRef(environment, thread),
      section = ThreadListSection.Unsent,
      sortKey = ascending(0) + "\u0000" + thread.value,
      title = null,
      projectId = ProjectId(""),
      projectTitle = "",
      environmentLabel = environmentLabel,
      providerInstanceId = null,
      providerLabel = null,
      status = RowStatus.Idle,
      statusSinceEpochMs = null,
      updatedAtEpochMs = 0,
      settledAtEpochMs = null,
      snoozedUntilEpochMs = null,
      pinned = false,
      unread = false,
      errorText = null,
      groupName = null,
      previewText = null,
      onHost = false,
    )

  private fun row(thread: ThreadSummary, projectTitle: String, unsent: Boolean, nowMs: Long, ask: ChildAsk? = null): ThreadListRow {
    val status = status(thread, nowMs, ask)
    val pinned = thread.pinnedAt.epochMs != Timestamp.ABSENT
    val snoozedUntil = thread.snoozedUntil.msOrNull()
    val snoozed = snoozedUntil != null && snoozedUntil > nowMs && !raisedHand(thread, ask)
    val settledAt = thread.settledAt.msOrNull()
    val settled =
      when (thread.settledOverride) {
        SettledOverride.Settled -> true
        SettledOverride.Active -> false
        else -> settledAt != null
      }
    val working = status == RowStatus.Working || status == RowStatus.Preparing || status == RowStatus.Waiting
    val section =
      when {
        unsent -> ThreadListSection.Unsent
        snoozed -> ThreadListSection.Snoozed
        settled -> ThreadListSection.Settled
        pinned -> ThreadListSection.Pinned
        working -> ThreadListSection.Working
        else -> ThreadListSection.Active
      }
    val createdAt = thread.createdAt.msOrNull() ?: 0L
    val updatedAt = thread.updatedAt.msOrNull() ?: createdAt
    val unsettledAt = thread.unsettledAt.msOrNull() ?: 0L
    val sortKey =
      when (section) {
        ThreadListSection.Pinned ->
          thread.pinOrderKey?.let { "0$it\u0000${thread.id.value}" } ?: prefixedSortKey('0', Long.MAX_VALUE - (thread.pinnedAt.msOrNull() ?: 0L), thread.id.value)
        ThreadListSection.Active ->
          thread.activeOrderKey?.let { "0$it\u0000${thread.id.value}" } ?: prefixedSortKey('1', Long.MAX_VALUE - maxOf(createdAt, unsettledAt), thread.id.value)
        ThreadListSection.Working -> sortKey(Long.MAX_VALUE - (thread.latestUserMessageAt.msOrNull() ?: updatedAt), thread.id.value)
        ThreadListSection.Snoozed -> sortKey(snoozedUntil ?: 0L, thread.id.value)
        ThreadListSection.Settled -> sortKey(Long.MAX_VALUE - (settledAt ?: updatedAt), thread.id.value)
        ThreadListSection.Unsent -> sortKey(createdAt, thread.id.value)
      }
    val unread = status == RowStatus.Done || status == RowStatus.Woke || (status == RowStatus.Failed && unseenFailure(thread))
    return ThreadListRow(
      ref = ThreadRef(environment, thread.id),
      section = section,
      sortKey = sortKey,
      title = thread.title,
      projectId = thread.projectId,
      projectTitle = projectTitle,
      environmentLabel = environmentLabel,
      providerInstanceId = thread.providerInstanceId,
      providerLabel = thread.model,
      status = status,
      statusSinceEpochMs = statusSince(thread, status),
      updatedAtEpochMs = updatedAt,
      settledAtEpochMs = settledAt,
      snoozedUntilEpochMs = snoozedUntil?.takeIf { snoozed },
      pinned = pinned,
      unread = unread,
      errorText = if (status == RowStatus.Failed || status == RowStatus.Limited) thread.lastError else null,
      groupName = thread.group?.name,
      previewText = thread.preview?.let { if (it.length > ThreadSummary.PREVIEW_LIMIT) it.substring(0, ThreadSummary.PREVIEW_LIMIT) else it },
    )
  }

  companion object {
    private val ORDER = compareBy<ThreadListRow>({ it.section.ordinal }, { it.sortKey })

    private fun isApproval(kind: RequestKind?): Boolean =
      kind == RequestKind.Command || kind == RequestKind.FileRead || kind == RequestKind.FileChange || kind == RequestKind.McpElicitation || kind == RequestKind.Permission

    fun isListed(thread: ThreadSummary): Boolean =
      thread.archivedAt.epochMs == Timestamp.ABSENT && thread.deletedAt.epochMs == Timestamp.ABSENT && thread.lineage.listed

    fun status(thread: ThreadSummary, nowMs: Long, ask: ChildAsk? = null): RowStatus {
      val kind = thread.pendingRequest?.kind
      if (isApproval(kind) || ask == ChildAsk.Approval) return RowStatus.Approval
      if (kind == RequestKind.UserInput || ask == ChildAsk.Input) return RowStatus.Input
      if (thread.backgroundTaskNeedsUser) return RowStatus.NeedsYou
      if (thread.pendingGuestMessageCount > 0) return RowStatus.Request
      val run = thread.status
      if (run == RunStatus.Running && thread.blockedOnThreadWait) return RowStatus.Waiting
      if (run == RunStatus.Preparing) return RowStatus.Preparing
      if (run == RunStatus.Queued || run == RunStatus.Starting || run == RunStatus.Running || run == RunStatus.Waiting) return RowStatus.Working
      if (thread.backgroundTaskCount > 0) return RowStatus.Waiting
      if (run == RunStatus.Failed) {
        if (thread.lastErrorClass == "usage_limit") return RowStatus.Limited
        return if (unseenFailure(thread)) RowStatus.Failed else RowStatus.Idle
      }
      if (woke(thread, nowMs)) return RowStatus.Woke
      if (unseenCompletion(thread)) return RowStatus.Done
      return RowStatus.Idle
    }

    private fun raisedHand(thread: ThreadSummary, ask: ChildAsk?): Boolean {
      val kind = thread.pendingRequest?.kind
      return ask != null || isApproval(kind) || kind == RequestKind.UserInput || (thread.status == RunStatus.Failed && unseenFailure(thread))
    }

    private fun woke(thread: ThreadSummary, nowMs: Long): Boolean {
      val wakeAt = thread.snoozedUntil.msOrNull() ?: return false
      if (wakeAt > nowMs) return false
      val visited = thread.lastVisitedAt.msOrNull() ?: return true
      return visited < wakeAt
    }

    fun unseenCompletion(thread: ThreadSummary): Boolean {
      if (thread.latestRunId == null) return false
      val run = thread.status
      val completed =
        when {
          thread.latestRunCompletedAtKnown -> thread.latestRunCompletedAt
          run == RunStatus.Idle || run.isTerminal -> thread.updatedAt
          else -> Timestamp.None
        }
      val completedAt = completed.msOrNull() ?: return false
      if (run == RunStatus.Interrupted || run == RunStatus.Cancelled) return false
      if (thread.latestRunQuiet) return false
      val visit = thread.lastVisitedAt
      if (visit.epochMs == Timestamp.ABSENT) return false
      val visited = visit.msOrNull() ?: return true
      return completedAt > visited
    }

    private fun unseenFailure(thread: ThreadSummary): Boolean {
      val visit = thread.lastVisitedAt
      if (visit.epochMs == Timestamp.ABSENT) return true
      val failedAt =
        thread.latestRunCompletedAt.msOrNull() ?: thread.latestRunStartedAt.msOrNull() ?: thread.latestRunRequestedAt.msOrNull() ?: return true
      val visited = visit.msOrNull() ?: return true
      return failedAt > visited
    }

    private fun statusSince(thread: ThreadSummary, status: RowStatus): Long? =
      when (status) {
        RowStatus.Working, RowStatus.Preparing ->
          thread.activityRunStartedAt.msOrNull() ?: thread.latestRunStartedAt.msOrNull() ?: thread.latestRunRequestedAt.msOrNull()
        RowStatus.Waiting -> thread.latestRunCompletedAt.msOrNull() ?: thread.latestRunStartedAt.msOrNull()
        RowStatus.Approval, RowStatus.Input -> thread.pendingRequest?.createdAt?.msOrNull()
        else -> null
      }

    private fun prefixedSortKey(prefix: Char, value: Long, id: String): String {
      val chars = CharArray(21 + id.length)
      chars[0] = prefix
      write19(chars, 1, value)
      chars[20] = '\u0000'
      for (i in id.indices) chars[21 + i] = id[i]
      return chars.concatToString()
    }

    private fun sortKey(value: Long, id: String): String {
      val chars = CharArray(20 + id.length)
      write19(chars, 0, value)
      chars[19] = '\u0000'
      for (i in id.indices) chars[20 + i] = id[i]
      return chars.concatToString()
    }

    private fun write19(out: CharArray, offset: Int, value: Long) {
      var n = value.coerceAtLeast(0)
      for (i in offset + 18 downTo offset) {
        out[i] = ('0'.code + (n % 10).toInt()).toChar()
        n /= 10
      }
    }

    private fun ascending(epochMs: Long): String = epochMs.coerceAtLeast(0).toString().padStart(19, '0')
  }
}
