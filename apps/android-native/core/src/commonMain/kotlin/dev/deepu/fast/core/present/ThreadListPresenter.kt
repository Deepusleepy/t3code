package dev.deepu.fast.core.present

import dev.deepu.fast.core.EnvironmentId
import dev.deepu.fast.core.ProjectId
import dev.deepu.fast.core.ThreadId
import dev.deepu.fast.core.ThreadRef
import dev.deepu.fast.core.domain.InputIntent
import dev.deepu.fast.core.domain.ItemStatus
import dev.deepu.fast.core.domain.LineageKind
import dev.deepu.fast.core.domain.RequestKind
import dev.deepu.fast.core.domain.RunStatus
import dev.deepu.fast.core.domain.SettledOverride
import dev.deepu.fast.core.domain.ThreadSummary
import dev.deepu.fast.core.domain.Timestamp
import dev.deepu.fast.core.domain.TurnItem
import dev.deepu.fast.core.present.derive.msOrNull
import dev.deepu.fast.core.wire.JsonReader
import dev.deepu.fast.core.wire.WireFault

internal fun linkedSummary(raw: String, pulls: Boolean): String? = try {
  val reader = JsonReader(raw)
  val labels = buildList {
    reader.beginArray()
    while (reader.nextElement()) {
      var label: String? = null
      var dismissed = false
      reader.beginObject()
      while (true) {
        when (reader.nextKeyString() ?: break) {
          "source" -> dismissed = reader.readStringOrNull() == "stack-dismissed"
          "number" -> if (pulls) label = "#${reader.readLong()}" else reader.skipValue()
          "key" -> if (!pulls) label = reader.readStringOrNull() else reader.skipValue()
          else -> reader.skipValue()
        }
      }
      if (!label.isNullOrBlank() && (!pulls || !dismissed)) add(label)
    }
  }
  reader.expectEnd()
  labels.joinToString().ifBlank { null }
} catch (_: WireFault) {
  null
}

internal val ThreadSummary.effectiveRequest
  get() = pendingRequest?.takeIf {
    it.kind != RequestKind.AuthRefresh &&
      (lineage.kind != LineageKind.Subagent && delegatedFrom == null ||
        !createdByProvider && (it.userOnly || ChildAsks.isLive(this)))
  }

private val TurnItem.UserMessage.steer: Boolean
  get() = inputIntent == InputIntent.Steer || inputIntent == InputIntent.PromotedQueuedToSteer

fun TurnItem.UserMessage.continuesSteerLabel(previous: TurnItem.UserMessage?): Boolean =
  steer && previous != null && previous.steer && (header.status != ItemStatus.Pending || previous.header.status == ItemStatus.Pending)

internal class ThreadListPresenter(val environment: EnvironmentId, private val environmentLabel: String?) {
  fun rowOf(summary: ThreadSummary, projectTitle: String, nowMs: Long): ThreadListRow = row(summary, projectTitle, false, nowMs, null)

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

  fun row(thread: ThreadSummary, projectTitle: String, unsent: Boolean, nowMs: Long, ask: ChildAsk?, children: List<WaitingSignal> = emptyList()): ThreadListRow {
    val status = status(thread, nowMs, ask)
    val pinned = thread.pinnedAt.epochMs != Timestamp.ABSENT
    val snoozedUntil = thread.snoozedUntil.msOrNull()
    val snoozed = isSnoozed(thread, nowMs, ask)
    val ref = ThreadRef(environment, thread.id)
    val settledAt = thread.settledAt.msOrNull()
    val settled = isSettled(thread)
    val attention = if (snoozed || settled) null else waiting(ref, thread, children) ?: resultOf(thread)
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
    val requestedAt = thread.latestRunRequestedAt.msOrNull()
    val completedAt = thread.latestRunCompletedAt.msOrNull()
    val returnedAt = maxOf(createdAt, unsettledAt, requestedAt ?: 0L, completedAt ?: 0L)
    val authoredAt = thread.latestUserAuthoredMessageAt
    val sentAt = if (authoredAt == null) requestedAt else authoredAt.msOrNull()
    val humanSend = maxOf(createdAt, sentAt ?: 0L)
    val sortKey =
      when (section) {
        ThreadListSection.Pinned ->
          thread.pinOrderKey?.takeIf { it.isNotBlank() }?.let { "0$it\u0000${thread.id.value}" }
            ?: prefixedSortKey('1', Long.MAX_VALUE - createdAt, thread.id.value)
        ThreadListSection.Active -> sortKey(Long.MAX_VALUE - returnedAt, thread.id.value)
        ThreadListSection.Working -> sortKey(Long.MAX_VALUE - humanSend, thread.id.value)
        ThreadListSection.Snoozed -> sortKey(snoozedUntil ?: 0L, sortKey(Long.MAX_VALUE - (thread.snoozedAt.msOrNull() ?: 0L), thread.id.value))
        ThreadListSection.Settled -> {
          val latest = maxOf(
            maxOf(thread.latestUserMessageAt.epochMs, thread.latestRunRequestedAt.epochMs),
            maxOf(thread.latestRunStartedAt.epochMs, thread.latestRunCompletedAt.epochMs),
          )
          settledKey(settledAt ?: if (latest > Timestamp.MALFORMED) latest else updatedAt, thread.id.value)
        }
        ThreadListSection.Unsent -> sortKey(createdAt, thread.id.value)
      }
    val unread = !settled && (attention is Attention.Result || status == RowStatus.Done || status == RowStatus.Woke ||
      status == RowStatus.Failed && unseenFailure(thread))
    return ThreadListRow(
      ref = ref,
      attention = attention,
      movedFrom = thread.movedFrom?.let { ThreadRef(it.environmentId ?: environment, it.threadId) }?.takeUnless { it == ref },
      departedTo = thread.departedTo?.let { ThreadRef(it.environmentId ?: environment, it.threadId) },
      createdAtEpochMs = createdAt,
      humanSendAtEpochMs = if (authoredAt == null) thread.latestUserMessageAt.msOrNull() else authoredAt.msOrNull() ?: thread.createdAt.msOrNull(),
      completedAtEpochMs = completedAt,
      activeOrderKey = thread.activeOrderKey?.takeIf { it.isNotBlank() },
      pinOrderKey = thread.pinOrderKey?.takeIf { it.isNotBlank() },
      workingSendAtEpochMs = humanSend,
      returnedAtEpochMs = returnedAt,
      failed = thread.status == RunStatus.Failed || thread.latestRunPermissionDenied == true,
      section = section,
      sortKey = sortKey,
      title = thread.title,
      branch = thread.branch,
      worktreePath = thread.worktreePath,
      pullRequests = thread.pullRequests,
      issues = thread.issues,
      runningSubagentCount = thread.runningSubagentCount,
      projectId = thread.projectId,
      projectTitle = projectTitle,
      environmentLabel = environmentLabel,
      providerInstanceId = thread.providerInstanceId,
      providerLabel = thread.model,
      status = status,
      statusSinceEpochMs = (attention as? Attention.Waiting)?.signals?.first()?.at?.msOrNull() ?: statusSince(thread, status),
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

  private fun waiting(ref: ThreadRef, thread: ThreadSummary, children: List<WaitingSignal>): Attention.Waiting? {
    val request = thread.effectiveRequest
    if (request == null && children.isEmpty() && thread.pendingGuestMessageCount == 0 && !thread.backgroundTaskNeedsUser) return null
    val signals = buildList {
      addAll(children)
      if (request != null) add(WaitingSignal(ref, request, request.createdAt))
      if (thread.pendingGuestMessageCount > 0) add(WaitingSignal(ref, null, Timestamp.None, guestCount = thread.pendingGuestMessageCount))
      if (thread.backgroundTaskNeedsUser) {
        val tasks = thread.backgroundTasks.filter { it.needsUser }
        if (tasks.isEmpty()) add(WaitingSignal(ref, null, thread.backgroundTaskNeedsUserAt))
        for (task in tasks) {
          val owner = task.childThread?.let { ThreadRef(environment, it) } ?: ref
          if (children.none { it.owner == owner }) add(WaitingSignal(owner, null, task.needsUserAt, taskId = task.id))
        }
      }
    }
    return Attention.Waiting(signals.sortedWith(signalOrder))
  }

  companion object {
    fun resultOf(thread: ThreadSummary): Attention.Result? =
      if (isSettled(thread)) null else unseenResult(thread)

    fun unseenResult(thread: ThreadSummary): Attention.Result? {
      val run = thread.status
      if (run != RunStatus.Completed && run != RunStatus.Failed && run != RunStatus.Idle) return null
      val failed = !thread.latestRunQuiet && (run == RunStatus.Failed || thread.latestRunPermissionDenied == true)
      if (!failed && (thread.latestRunId == null || !thread.lastVisitedAtKnown)) return null
      val at = when {
        thread.latestRunQuiet -> thread.lastResultAt.takeIf { it.isPresent && (!thread.latestRunCompletedAt.isPresent || it < thread.latestRunCompletedAt) } ?: return null
        thread.latestRunCompletedAt.isPresent -> thread.latestRunCompletedAt
        thread.lastResultAt.isPresent -> thread.lastResultAt
        failed -> thread.latestRunStartedAt.orElse(thread.latestRunRequestedAt)
        !thread.latestRunCompletedAtKnown -> thread.updatedAt
        else -> return null
      }
      if (!at.isPresent || thread.lastVisitedAt >= at) return null
      return Attention.Result(thread.latestRunId, at, failed)
    }

    private fun isApproval(kind: RequestKind?): Boolean =
      kind == RequestKind.Command || kind == RequestKind.FileRead || kind == RequestKind.FileChange || kind == RequestKind.McpElicitation || kind == RequestKind.Permission

    fun isListed(thread: ThreadSummary): Boolean =
      thread.archivedAt.epochMs == Timestamp.ABSENT && thread.deletedAt.epochMs == Timestamp.ABSENT && thread.lineage.listed

    fun status(thread: ThreadSummary, nowMs: Long, ask: ChildAsk? = null): RowStatus {
      val kind = thread.effectiveRequest?.kind
      if (isApproval(kind) || ask == ChildAsk.Approval) return RowStatus.Approval
      if (kind == RequestKind.UserInput || ask == ChildAsk.Input) return RowStatus.Input
      if (thread.backgroundTaskNeedsUser) return RowStatus.NeedsYou
      if (thread.pendingGuestMessageCount > 0) return RowStatus.Request
      val run = thread.status
      if (run == RunStatus.Running && thread.blockedOnThreadWait) return RowStatus.Waiting
      if (run == RunStatus.Preparing) return RowStatus.Preparing
      if (run == RunStatus.Queued || run == RunStatus.Starting || run == RunStatus.Running || run == RunStatus.Waiting) return RowStatus.Working
      if (thread.backgroundTasks.isNotEmpty()) return RowStatus.Waiting
      if (run == RunStatus.Failed || thread.latestRunPermissionDenied == true) {
        if (thread.lastErrorClass == "usage_limit") return RowStatus.Limited
        if (unseenFailure(thread)) return RowStatus.Failed
      }
      if (woke(thread, nowMs, ask)) return RowStatus.Woke
      if (unseenCompletion(thread)) return RowStatus.Done
      return RowStatus.Idle
    }

    /** Whether [thread] sleeps in the list now. One that asks for the user is up whatever its snooze says. */
    fun isSnoozed(thread: ThreadSummary, nowMs: Long, ask: ChildAsk?): Boolean = (thread.snoozedUntil.msOrNull() ?: 0) > nowMs && !raisedHand(thread, ask)

    fun isSettled(thread: ThreadSummary): Boolean =
      when (thread.settledOverride) {
        SettledOverride.Settled -> true
        SettledOverride.Active -> false
        SettledOverride.Unknown, null -> thread.settledAt.isPresent
      }

    private fun pendingQuestionAt(thread: ThreadSummary): Long? {
      val reqAt = thread.effectiveRequest?.takeIf { it.kind == RequestKind.UserInput }?.createdAt?.msOrNull()
      val bgAt = if (thread.backgroundTaskNeedsUser) {
        thread.backgroundTasks.filter { it.needsUser }.maxOfOrNull { it.needsUserAt }?.msOrNull() ?: thread.backgroundTaskNeedsUserAt.msOrNull()
      } else null
      return when {
        reqAt == null -> bgAt
        bgAt == null -> reqAt
        else -> maxOf(reqAt, bgAt)
      }
    }

    private fun failureEdgeAt(thread: ThreadSummary): Long? {
      if (thread.status != RunStatus.Failed && thread.latestRunPermissionDenied != true) return null
      return thread.latestRunCompletedAt.msOrNull() ?: thread.lastResultAt.msOrNull()
        ?: if (!thread.latestRunCompletedAtKnown) thread.latestRunStartedAt.msOrNull() ?: thread.latestRunRequestedAt.msOrNull() else null
    }

    private fun raisedHand(thread: ThreadSummary, ask: ChildAsk?): Boolean {
      val request = thread.effectiveRequest
      if (request != null && request.kind != RequestKind.UserInput) return true
      val hasQuestion = request?.kind == RequestKind.UserInput || thread.backgroundTaskNeedsUser
      val snoozedAt = thread.snoozedAt.msOrNull()
      if (hasQuestion) {
        if (request?.kind == RequestKind.UserInput && !request.createdAt.isPresent) return true
        if (thread.backgroundTasks.any { it.needsUser && !it.needsUserAt.isPresent }) return true
        val questionAt = pendingQuestionAt(thread)
        if (snoozedAt == null || questionAt == null || questionAt > snoozedAt) return true
      }
      if (ask != null) return true
      if (thread.pendingGuestMessageCount > 0) return true
      if (thread.status == RunStatus.Failed || thread.latestRunPermissionDenied == true) {
        val failedAt = failureEdgeAt(thread)
        if (snoozedAt == null || (failedAt != null && failedAt > snoozedAt)) return true
      }
      return false
    }

    private fun wokeAt(thread: ThreadSummary, nowMs: Long, ask: ChildAsk?): Long? {
      val wakeAt = thread.snoozedUntil.msOrNull() ?: return null
      if (raisedHand(thread, ask)) {
        val snoozedAt = thread.snoozedAt.msOrNull()
        val failedAt = failureEdgeAt(thread)
        val questionAt = pendingQuestionAt(thread)
        val freshFailure = failedAt != null && (snoozedAt == null || failedAt > snoozedAt)
        val freshQuestion = questionAt != null && snoozedAt != null && questionAt > snoozedAt
        if (freshFailure && (!freshQuestion || failedAt >= questionAt)) return failedAt
        if (freshQuestion) return questionAt
        return thread.effectiveRequest?.createdAt?.msOrNull() ?: snoozedAt
      }
      return if (wakeAt <= nowMs) wakeAt else null
    }

    private fun woke(thread: ThreadSummary, nowMs: Long, ask: ChildAsk?): Boolean {
      if (isSettled(thread)) return false
      val wakeAt = wokeAt(thread, nowMs, ask) ?: return false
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
      if (run == RunStatus.Interrupted || run == RunStatus.Cancelled || run == RunStatus.RolledBack) return false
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
        RowStatus.Approval, RowStatus.Input -> thread.effectiveRequest?.createdAt?.msOrNull()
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
