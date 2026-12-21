package dev.deepu.fast.core.present

import dev.deepu.fast.core.EnvironmentId
import dev.deepu.fast.core.ProjectId
import dev.deepu.fast.core.ThreadId
import dev.deepu.fast.core.ThreadRef
import dev.deepu.fast.core.domain.RecordMap
import dev.deepu.fast.core.domain.RequestKind
import dev.deepu.fast.core.domain.RunStatus
import dev.deepu.fast.core.domain.SettledOverride
import dev.deepu.fast.core.domain.ThreadSummary
import dev.deepu.fast.core.domain.Timestamp
import dev.deepu.fast.core.present.derive.msOrNull

internal class ThreadListPresenter(val environment: EnvironmentId, private val environmentLabel: String?) {
  fun rowOf(summary: ThreadSummary, projectTitle: String, nowMs: Long): ThreadListRow = row(summary, projectTitle, false, nowMs, false)

  fun unsentOnly(thread: ThreadId): ThreadListRow =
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

  fun row(thread: ThreadSummary, projectTitle: String, unsent: Boolean, nowMs: Long, childSignal: Boolean): ThreadListRow {
    val status = status(thread, nowMs, childSignal)
    val pinned = thread.pinnedAt.epochMs != Timestamp.ABSENT
    val snoozedUntil = thread.snoozedUntil.msOrNull()
    val snoozed = snoozedUntil != null && snoozedUntil > nowMs && !raisedHand(thread, childSignal)
    val settledAt = thread.settledAt.msOrNull()
    val settled = isSettled(thread)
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
        ThreadListSection.Settled -> settledKey(settledAt ?: updatedAt, thread.id.value)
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
    private const val MAX_CHILD_DEPTH = 16

    private fun isApproval(kind: RequestKind?): Boolean =
      kind == RequestKind.Command || kind == RequestKind.FileRead || kind == RequestKind.FileChange || kind == RequestKind.McpElicitation || kind == RequestKind.Permission

    fun isListed(thread: ThreadSummary): Boolean =
      thread.archivedAt.epochMs == Timestamp.ABSENT && thread.deletedAt.epochMs == Timestamp.ABSENT && thread.lineage.listed

    fun status(thread: ThreadSummary, nowMs: Long): RowStatus = status(thread, nowMs, childSignal = false)

    internal fun status(thread: ThreadSummary, nowMs: Long, childSignal: Boolean): RowStatus {
      val kind = thread.pendingRequest?.kind
      if (isApproval(kind)) return RowStatus.Approval
      if (kind == RequestKind.UserInput) return RowStatus.Input
      if (thread.backgroundTaskNeedsUser) return RowStatus.NeedsYou
      if (thread.pendingGuestMessageCount > 0) return RowStatus.Request
      val run = thread.status
      if (run == RunStatus.Running && thread.blockedOnThreadWait) return RowStatus.Waiting
      if (run == RunStatus.Preparing) return RowStatus.Preparing
      if (run == RunStatus.Queued || run == RunStatus.Starting || run == RunStatus.Running || run == RunStatus.Waiting) return RowStatus.Working
      if (thread.backgroundTaskCount > 0) return RowStatus.Waiting
      if (run == RunStatus.Failed) {
        if (thread.lastErrorClass == "usage_limit") return RowStatus.Limited
        if (unseenFailure(thread)) return RowStatus.Failed
      }
      if (woke(thread, nowMs, childSignal)) return RowStatus.Woke
      if (unseenCompletion(thread)) return RowStatus.Done
      return RowStatus.Idle
    }

    private fun isLiveRun(thread: ThreadSummary): Boolean =
      thread.status == RunStatus.Preparing || thread.status == RunStatus.Starting || thread.status == RunStatus.Running || thread.status == RunStatus.Waiting

    /** The threads a hidden child below them asks the user through, or null when no hidden child asks anything. */
    fun askedThroughChildren(threads: RecordMap<ThreadSummary>): Set<String>? {
      var asked: HashSet<String>? = null
      threads.forEach { child ->
        if (child.lineage.listed || child.archivedAt.epochMs != Timestamp.ABSENT || child.deletedAt.epochMs != Timestamp.ABSENT) return@forEach
        val kind = child.pendingRequest?.kind
        val approval = kind != null && kind != RequestKind.UserInput && kind != RequestKind.AuthRefresh
        if (!approval && kind != RequestKind.UserInput && !child.backgroundTaskNeedsUser) return@forEach
        val flagged = asked ?: HashSet<String>().also { asked = it }
        var below = child
        repeat(MAX_CHILD_DEPTH) {
          val parent = below.lineage.parent?.let { threads[it.value] } ?: return@forEach
          if (!approval && isLiveRun(parent)) return@forEach
          flagged += parent.id.value
          if (parent.lineage.listed) return@forEach
          below = parent
        }
      }
      return asked
    }

    private fun isSettled(thread: ThreadSummary): Boolean =
      when (thread.settledOverride) {
        SettledOverride.Settled -> true
        SettledOverride.Active -> false
        else -> thread.settledAt.msOrNull() != null
      }

    private fun pendingQuestionAt(thread: ThreadSummary): Long? {
      val reqAt = if (thread.pendingRequest?.kind == RequestKind.UserInput) thread.pendingRequest.createdAt.msOrNull() else null
      val bgAt = if (thread.backgroundTaskNeedsUser) thread.backgroundTaskNeedsUserAt.msOrNull() else null
      return when {
        reqAt == null -> bgAt
        bgAt == null -> reqAt
        else -> maxOf(reqAt, bgAt)
      }
    }

    private fun failureEdgeAt(thread: ThreadSummary): Long? {
      if (thread.status != RunStatus.Failed) return null
      if (thread.latestRunId != null) {
        return if (thread.latestRunCompletedAtKnown) thread.latestRunCompletedAt.msOrNull() else thread.updatedAt.msOrNull()
      }
      return thread.updatedAt.msOrNull()
    }

    internal fun raisedHand(thread: ThreadSummary, childSignal: Boolean): Boolean {
      val request = thread.pendingRequest
      if (request != null && request.kind != RequestKind.UserInput) return true
      val hasQuestion = request?.kind == RequestKind.UserInput || thread.backgroundTaskNeedsUser
      val snoozedAt = thread.snoozedAt.msOrNull()
      if (hasQuestion) {
        val questionAt = pendingQuestionAt(thread)
        if (snoozedAt == null || questionAt == null || questionAt > snoozedAt) return true
      }
      if (childSignal) return true
      if (thread.pendingGuestMessageCount > 0) return true
      if (thread.status == RunStatus.Failed) {
        val failedAt = failureEdgeAt(thread)
        if (snoozedAt == null || (failedAt != null && failedAt > snoozedAt)) return true
      }
      return false
    }

    private fun wokeAt(thread: ThreadSummary, nowMs: Long, childSignal: Boolean): Long? {
      val wakeAt = thread.snoozedUntil.msOrNull() ?: return null
      if (raisedHand(thread, childSignal)) {
        val snoozedAt = thread.snoozedAt.msOrNull()
        val failedAt = if (thread.status == RunStatus.Failed) failureEdgeAt(thread) else null
        val questionAt = pendingQuestionAt(thread)
        val freshFailure = failedAt != null && (snoozedAt == null || failedAt > snoozedAt)
        val freshQuestion = questionAt != null && snoozedAt != null && questionAt > snoozedAt
        if (freshFailure && (!freshQuestion || failedAt >= questionAt)) return failedAt
        if (freshQuestion) return questionAt
        return thread.updatedAt.msOrNull() ?: snoozedAt
      }
      return if (wakeAt <= nowMs) wakeAt else null
    }

    private fun woke(thread: ThreadSummary, nowMs: Long, childSignal: Boolean): Boolean {
      if (isSettled(thread)) return false
      val wakeAt = wokeAt(thread, nowMs, childSignal) ?: return false
      val visited = thread.lastVisitedAt.msOrNull()
      if (visited != null && visited >= wakeAt) return false
      val completed =
        if (thread.latestRunCompletedAtKnown) thread.latestRunCompletedAt.msOrNull()
        else if (thread.status == RunStatus.Idle || thread.status.isTerminal) thread.updatedAt.msOrNull()
        else null
      if (completed != null && completed >= wakeAt) return false
      return true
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

    /** The sort key of a settled row, which is also how far down the shelf a page cursor reaches. */
    fun settledKey(settledAtMs: Long, id: String): String = sortKey(Long.MAX_VALUE - settledAtMs, id)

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
