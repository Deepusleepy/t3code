package dev.deepu.fast.core.sync

import dev.deepu.fast.core.EnvironmentId
import dev.deepu.fast.core.ProjectId
import dev.deepu.fast.core.ThreadId
import dev.deepu.fast.core.ThreadRef
import dev.deepu.fast.core.model.RowStatus
import dev.deepu.fast.core.model.ThreadListRow
import dev.deepu.fast.core.model.ThreadListSection
import dev.deepu.fast.core.net.array
import dev.deepu.fast.core.net.bool
import dev.deepu.fast.core.net.isNullOrAbsent
import dev.deepu.fast.core.net.long
import dev.deepu.fast.core.net.obj
import dev.deepu.fast.core.net.requireString
import dev.deepu.fast.core.net.string
import kotlinx.serialization.json.JsonObject

/**
 * Turns shell thread rows into list rows, following the reference client's status precedence
 * (client-runtime threadStatus.ts), section precedence (threadList.ts) and unseen-completion rule.
 */
object ThreadListDeriver {
  private val approvalKinds = setOf("command", "file-read", "file-change", "mcp-elicitation", "permission")
  private val activeRunStatuses = setOf("queued", "starting", "running", "waiting")
  private val terminalRunStatuses = setOf("completed", "interrupted", "failed", "cancelled", "rolled_back")

  fun isListed(thread: JsonObject): Boolean {
    if (!thread.isNullOrAbsent("archivedAt") || !thread.isNullOrAbsent("deletedAt")) return false
    val lineage = thread.obj("lineage")
    return lineage?.string("relationshipToParent") != "subagent"
  }

  fun row(environmentId: EnvironmentId, environmentLabel: String?, thread: JsonObject, project: JsonObject?, nowMs: Long): ThreadListRow {
    val status = status(thread, nowMs)
    val pinned = !thread.isNullOrAbsent("pinnedAt")
    val snoozedUntil = Timestamps.parseMs(thread.string("snoozedUntil"))
    val snoozed = snoozedUntil != null && snoozedUntil > nowMs && !raisedHand(thread)
    val settledAt = Timestamps.parseMs(thread.string("settledAt"))
    val settled = when (thread.string("settledOverride")) {
      "settled" -> true
      "active" -> false
      else -> settledAt != null
    }
    val working = status == RowStatus.Working || status == RowStatus.Preparing || status == RowStatus.Waiting
    val section =
      when {
        snoozed -> ThreadListSection.Snoozed
        settled -> ThreadListSection.Settled
        pinned -> ThreadListSection.Pinned
        working -> ThreadListSection.Working
        else -> ThreadListSection.Active
      }
    val createdAt = Timestamps.parseMs(thread.string("createdAt")) ?: 0L
    val updatedAt = Timestamps.parseMs(thread.string("updatedAt")) ?: createdAt
    val unsettledAt = Timestamps.parseMs(thread.string("unsettledAt")) ?: 0L
    val sortKey =
      when (section) {
        ThreadListSection.Pinned -> "0" + (thread.string("pinOrderKey") ?: descending(Timestamps.parseMs(thread.string("pinnedAt")) ?: 0L))
        ThreadListSection.Active ->
          thread.string("activeOrderKey")?.let { "0$it" } ?: ("1" + descending(maxOf(createdAt, unsettledAt)))
        ThreadListSection.Working -> descending(Timestamps.parseMs(thread.string("latestUserMessageAt")) ?: updatedAt)
        ThreadListSection.Snoozed -> ascending(snoozedUntil ?: 0L)
        ThreadListSection.Settled -> descending(settledAt ?: updatedAt)
        ThreadListSection.Unsent -> ascending(createdAt)
      } + "\u0000" + thread.requireString("id")
    val unread = status == RowStatus.Done || status == RowStatus.Woke || (status == RowStatus.Failed && unseenFailure(thread))
    val errorText = if (status == RowStatus.Failed || status == RowStatus.Limited) thread.string("lastError") else null
    return ThreadListRow(
      ref = ThreadRef(environmentId, ThreadId(thread.requireString("id"))),
      section = section,
      sortKey = sortKey,
      title = thread.string("title").orEmpty(),
      projectId = ProjectId(thread.string("projectId").orEmpty()),
      projectTitle = project?.string("title").orEmpty(),
      environmentLabel = environmentLabel,
      providerInstanceId = thread.string("providerInstanceId"),
      providerLabel = thread.obj("modelSelection")?.string("model"),
      status = status,
      statusSinceEpochMs = statusSince(thread, status),
      updatedAtEpochMs = updatedAt,
      settledAtEpochMs = settledAt,
      snoozedUntilEpochMs = snoozedUntil?.takeIf { snoozed },
      pinned = pinned,
      unread = unread,
      errorText = errorText,
      groupName = thread.obj("group")?.string("name"),
      previewText = thread.obj("latestVisibleMessage")?.string("text")?.let { if (it.length > 240) it.substring(0, 240) else it },
    )
  }

  fun status(thread: JsonObject, nowMs: Long): RowStatus {
    val request = thread.obj("pendingRuntimeRequest")
    val kind = request?.string("kind")
    if (kind in approvalKinds) return RowStatus.Approval
    if (kind == "user_input") return RowStatus.Input
    if (needsUserAction(thread)) return RowStatus.NeedsYou
    if ((thread.long("pendingGuestMessageCount") ?: 0L) > 0L) return RowStatus.Request
    val runStatus = thread.string("status")
    if (runStatus == "running" && thread.bool("blockedOnThreadWait") == true) return RowStatus.Waiting
    if (runStatus == "preparing") return RowStatus.Preparing
    if (runStatus in activeRunStatuses) return RowStatus.Working
    if (!thread.array("pendingBackgroundTasks").isNullOrEmpty()) return RowStatus.Waiting
    if (runStatus == "failed") {
      if (thread.string("lastErrorClass") == "usage_limit") return RowStatus.Limited
      return if (unseenFailure(thread)) RowStatus.Failed else RowStatus.Idle
    }
    if (woke(thread, nowMs)) return RowStatus.Woke
    if (unseenCompletion(thread)) return RowStatus.Done
    return RowStatus.Idle
  }

  private fun needsUserAction(thread: JsonObject): Boolean =
    thread.array("pendingBackgroundTasks").orEmpty().any { (it as? JsonObject)?.bool("needsUserAction") == true }

  private fun raisedHand(thread: JsonObject): Boolean {
    val kind = thread.obj("pendingRuntimeRequest")?.string("kind")
    return kind in approvalKinds || kind == "user_input" || (thread.string("status") == "failed" && unseenFailure(thread))
  }

  private fun woke(thread: JsonObject, nowMs: Long): Boolean {
    val wakeAt = Timestamps.parseMs(thread.string("snoozedUntil")) ?: return false
    if (wakeAt > nowMs) return false
    val visited = Timestamps.parseMs(thread.string("lastVisitedAt")) ?: return true
    return visited < wakeAt
  }

  /** Mirrors hasUnseenCompletion: a missing visit is not unseen, an unparseable one is. */
  fun unseenCompletion(thread: JsonObject): Boolean {
    if (thread.isNullOrAbsent("latestRunId")) return false
    val runStatus = thread.string("status")
    val completedText =
      if (thread.containsKey("latestRunCompletedAt")) thread.string("latestRunCompletedAt")
      else if (runStatus == "idle" || runStatus in terminalRunStatuses) thread.string("updatedAt")
      else null
    val completedAt = Timestamps.parseMs(completedText) ?: return false
    if (runStatus == "interrupted" || runStatus == "cancelled") return false
    if (thread.bool("latestRunQuiet") == true) return false
    val visitText = thread.string("lastVisitedAt")
    if (visitText.isNullOrEmpty()) return false
    val visited = Timestamps.parseMs(visitText) ?: return true
    return completedAt > visited
  }

  private fun unseenFailure(thread: JsonObject): Boolean {
    val visitText = thread.string("lastVisitedAt") ?: return true
    val failedAt =
      Timestamps.parseMs(thread.string("latestRunCompletedAt"))
        ?: Timestamps.parseMs(thread.string("latestRunStartedAt"))
        ?: Timestamps.parseMs(thread.string("latestRunRequestedAt"))
        ?: return true
    val visited = Timestamps.parseMs(visitText) ?: return true
    return failedAt > visited
  }

  private fun statusSince(thread: JsonObject, status: RowStatus): Long? =
    when (status) {
      RowStatus.Working, RowStatus.Preparing ->
        Timestamps.parseMs(thread.string("activityRunStartedAt")) ?: Timestamps.parseMs(thread.string("latestRunStartedAt"))
          ?: Timestamps.parseMs(thread.string("latestRunRequestedAt"))
      RowStatus.Waiting -> Timestamps.parseMs(thread.string("latestRunCompletedAt")) ?: Timestamps.parseMs(thread.string("latestRunStartedAt"))
      RowStatus.Approval, RowStatus.Input -> Timestamps.parseMs(thread.obj("pendingRuntimeRequest")?.string("createdAt"))
      else -> null
    }

  private fun descending(epochMs: Long): String = (Long.MAX_VALUE - epochMs).toString().padStart(19, '0')

  private fun ascending(epochMs: Long): String = epochMs.coerceAtLeast(0).toString().padStart(19, '0')
}
