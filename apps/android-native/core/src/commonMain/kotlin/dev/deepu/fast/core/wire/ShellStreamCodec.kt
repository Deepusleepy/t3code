package dev.deepu.fast.core.wire

import dev.deepu.fast.core.ProjectId
import dev.deepu.fast.core.RunId
import dev.deepu.fast.core.RuntimeRequestId
import dev.deepu.fast.core.ThreadId
import dev.deepu.fast.core.domain.Lineage
import dev.deepu.fast.core.domain.LoadState
import dev.deepu.fast.core.domain.OlderSettled
import dev.deepu.fast.core.domain.OptIn
import dev.deepu.fast.core.domain.PendingRequest
import dev.deepu.fast.core.domain.Project
import dev.deepu.fast.core.domain.RawJson
import dev.deepu.fast.core.domain.RecordMap
import dev.deepu.fast.core.domain.RunStatus
import dev.deepu.fast.core.domain.Seq
import dev.deepu.fast.core.domain.ShellLocation
import dev.deepu.fast.core.domain.ShellStreamValue
import dev.deepu.fast.core.domain.ThreadField
import dev.deepu.fast.core.domain.ThreadGroup
import dev.deepu.fast.core.domain.ThreadPatch
import dev.deepu.fast.core.domain.ThreadSummary
import dev.deepu.fast.core.domain.Timestamp

internal object ShellItemKeys : KeyTable() {
  val kind = key("kind")
  val sequence = key("sequence")
  val snapshot = key("snapshot")
  val resolvedRepositoryIdentityRoots = key("resolvedRepositoryIdentityRoots")
  val compactShell = key("compactShell")
  val ids = key("ids")
  val project = key("project")
  val projectId = key("projectId")
  val thread = key("thread")
  val threadId = key("threadId")
  val location = key("location")
  val patch = key("patch")
  val throughSequence = key("throughSequence")
}

internal object ShellItemKinds : KeyTable() {
  val snapshot = key("snapshot")
  val threadUpdated = key("thread.updated")
  val threadPatched = key("thread.patched")
  val threadRemoved = key("thread.removed")
  val projectUpdated = key("project.updated")
  val projectRemoved = key("project.removed")
  val cursor = key("cursor")
  val synchronized = key("synchronized")
  val snapshotRequired = key("snapshot-required")
}

internal object ShellSnapshotKeys : KeyTable() {
  val snapshotSequence = key("snapshotSequence")
  val projects = key("projects")
  val threads = key("threads")
  val olderSettled = key("olderSettled")

  init {
    skip("archivedThreads", "schemaVersion")
  }
}

internal object OlderSettledKeys : KeyTable() {
  val before = key("before")
  val asOfSequence = key("asOfSequence")
  val counts = key("counts")
}

internal object SettledCountKeys : KeyTable() {
  val projectId = key("projectId")
  val count = key("count")
}

internal object ShellThreadKeys : KeyTable() {
  val id = key("id")
  val projectId = key("projectId")
  val title = key("title")
  val providerInstanceId = key("providerInstanceId")
  val modelSelection = key("modelSelection")
  val runtimeMode = key("runtimeMode")
  val interactionMode = key("interactionMode")
  val branch = key("branch")
  val worktreePath = key("worktreePath")
  val lineage = key("lineage")
  val latestRunId = key("latestRunId")
  val activeRunId = key("activeRunId")
  val status = key("status")
  val blockedOnThreadWait = key("blockedOnThreadWait")
  val latestRunRequestedAt = key("latestRunRequestedAt")
  val latestRunStartedAt = key("latestRunStartedAt")
  val latestRunCompletedAt = key("latestRunCompletedAt")
  val latestRunQuiet = key("latestRunQuiet")
  val activityRunStartedAt = key("activityRunStartedAt")
  val lastError = key("lastError")
  val lastErrorClass = key("lastErrorClass")
  val pendingRuntimeRequest = key("pendingRuntimeRequest")
  val pendingGuestMessageCount = key("pendingGuestMessageCount")
  val latestVisibleMessage = key("latestVisibleMessage")
  val latestUserMessageAt = key("latestUserMessageAt")
  val pendingBackgroundTasks = key("pendingBackgroundTasks")
  val itemCount = key("itemCount")
  val createdAt = key("createdAt")
  val updatedAt = key("updatedAt")
  val archivedAt = key("archivedAt")
  val settledAt = key("settledAt")
  val settledOverride = key("settledOverride")
  val unsettledAt = key("unsettledAt")
  val snoozedUntil = key("snoozedUntil")
  val pinnedAt = key("pinnedAt")
  val pinOrderKey = key("pinOrderKey")
  val activeOrderKey = key("activeOrderKey")
  val group = key("group")
  val lastVisitedAt = key("lastVisitedAt")
  val deletedAt = key("deletedAt")

  init {
    skip(
      "activeOrderAt", "activeProviderThreadId", "activityRunStatus", "autoSettleDisabledAt", "branchPullRequest", "createdBy",
      "creationSource", "delegatedFrom", "forkedFrom", "goal", "handoff", "hasActionableProposedPlan", "historyOrigin", "issues",
      "lastErrorCode", "lastTitleRegeneration", "latestRunBackgroundWake", "latestRunStopRequested", "latestUserAuthoredMessageAt",
      "limitRecovery", "linkOrigin", "linkedPullRequest", "opens", "providerInstanceHistory", "pullRequests", "runningSubagentCount",
      "snoozedAt", "tags", "titleRegeneration", "toolOverrides", "usageLimitResetAt", "visibleItemCount", "workflowRun",
    )
  }
}

internal object PendingRequestKeys : KeyTable() {
  val id = key("id")
  val kind = key("kind")
  val createdAt = key("createdAt")

  init {
    skip("blocking", "userOnly")
  }
}

internal object VisibleMessageKeys : KeyTable() {
  val text = key("text")

  init {
    skip("id", "role", "updatedAt")
  }
}

internal object BackgroundTaskKeys : KeyTable() {
  val needsUserAction = key("needsUserAction")

  init {
    skip(
      "awaited", "childThreadId", "command", "description", "itemId", "kind", "nativeItemId", "needsUserActionAt", "parentTaskId",
      "providerInstanceId", "runId", "sourceThreadId", "taskId",
    )
  }
}

internal object GroupKeys : KeyTable() {
  val id = key("id")
  val name = key("name")
}

internal object ProjectKeys : KeyTable() {
  val id = key("id")
  val title = key("title")
  val workspaceRoot = key("workspaceRoot")
  val repositoryIdentity = key("repositoryIdentity")
  val createdAt = key("createdAt")
  val updatedAt = key("updatedAt")

  init {
    skip(
      "archivedAt", "autoPull", "defaultModelSelection", "defaultThreadEnvMode", "faviconPath", "hasCustomTitle", "pinnedAt",
      "projectIcon", "scripts", "trackedFolders",
    )
  }
}

internal val locations = Tokens(ShellLocation.Active, "active" to ShellLocation.Active, "archive" to ShellLocation.Archive)

/**
 * Decodes one `subscribeShell` stream. The compact shell form needs no flag here: a field the host
 * left out reads as the default the host documents, so compact and full rows decode to the same summary.
 */
class ShellStreamCodec {
  private val reader = JsonReader()
  private val records = RecordReader(reader)
  private val members = IntArray(ShellItemKeys.read.size)
  private var ids: Array<String?>? = null
  private val internedOrNull: (JsonReader) -> String? = { interned() }

  /** Decodes the stream value in `text[start, end)`. Throws [WireFault] when a known record is malformed. */
  fun decode(text: String, start: Int = 0, end: Int = text.length): ShellStreamValue {
    reader.reset(text, start, end)
    val value = value()
    reader.expectEnd()
    return value
  }

  /**
   * Decodes each element of the chunk `values` array in `text[start, end)` and hands it to [emit] in
   * order. Values before a malformed one are emitted before the [WireFault] is thrown.
   */
  fun decodeValues(text: String, start: Int, end: Int, emit: (ShellStreamValue) -> Unit) {
    val r = reader
    r.reset(text, start, end)
    r.beginArray()
    while (r.nextElement()) emit(value())
    r.expectEnd()
  }

  private fun value(): ShellStreamValue {
    val r = reader
    r.indexMembers(ShellItemKeys, members)
    val resume = r.pos
    if (!seek(ShellItemKeys.kind)) throw WireFault("shell value without kind")
    val value =
      when (r.readToken(ShellItemKinds)) {
        ShellItemKinds.snapshot -> snapshot()
        ShellItemKinds.threadUpdated -> {
          val sequence = sequence()
          val location = location()
          val compact = seek(ShellItemKeys.compactShell) && r.readBoolean()
          require(ShellItemKeys.thread)
          ShellStreamValue.ThreadUpdated(sequence, location, thread(null, compact).values(null))
        }
        ShellItemKinds.threadPatched -> {
          val sequence = sequence()
          val location = location()
          require(ShellItemKeys.threadId)
          val threadId = ThreadId(r.readString())
          require(ShellItemKeys.patch)
          ShellStreamValue.ThreadPatched(sequence, location, threadId, thread(threadId, compact = false).let { ThreadPatch(it.values(threadId), it.present) })
        }
        ShellItemKinds.threadRemoved -> {
          val sequence = sequence()
          val location = location()
          require(ShellItemKeys.threadId)
          ShellStreamValue.ThreadRemoved(sequence, location, ThreadId(r.readString()))
        }
        ShellItemKinds.projectUpdated -> {
          val sequence = sequence()
          require(ShellItemKeys.project)
          ShellStreamValue.ProjectUpdated(sequence, project())
        }
        ShellItemKinds.projectRemoved -> {
          val sequence = sequence()
          require(ShellItemKeys.projectId)
          ShellStreamValue.ProjectRemoved(sequence, ProjectId(r.readString()))
        }
        ShellItemKinds.cursor -> ShellStreamValue.Cursor(sequence())
        ShellItemKinds.synchronized -> ShellStreamValue.Synchronized(if (seek(ShellItemKeys.throughSequence) && !r.readNull()) Seq(r.readLong()) else Seq.None)
        ShellItemKinds.snapshotRequired -> ShellStreamValue.SnapshotRequired
        else -> throw WireFault("unknown shell stream kind")
      }
    r.pos = resume
    return value
  }

  private fun seek(key: Int): Boolean {
    val offset = members[key]
    if (offset == ABSENT) return false
    reader.pos = offset
    return true
  }

  private fun require(key: Int) {
    if (!seek(key)) throw WireFault("shell value without ${ShellItemKeys.nameOf(key)}")
  }

  private fun sequence(): Seq {
    require(ShellItemKeys.sequence)
    return Seq(reader.readLong())
  }

  private fun location(): ShellLocation = if (seek(ShellItemKeys.location)) locations.read(reader) else ShellLocation.Active

  private fun interned(): String? {
    val r = reader
    if (r.readNull()) return null
    if (!r.isNumber()) return r.readPooled(records.pool)
    val table = ids ?: throw WireFault("string index without an id table", OptIn.ShellCompactIds)
    val index = r.readLong()
    if (index < 0 || index >= table.size) throw WireFault("string index $index outside the table", OptIn.ShellCompactIds)
    return table[index.toInt()] ?: throw WireFault("id table entry $index is not a string", OptIn.ShellCompactIds)
  }

  private fun snapshot(): ShellStreamValue {
    val r = reader
    val compact = seek(ShellItemKeys.compactShell) && r.readBoolean()
    ids = if (seek(ShellItemKeys.ids) && r.isArray()) records.idTable() else null
    try {
      val roots = if (seek(ShellItemKeys.resolvedRepositoryIdentityRoots)) records.strings() else null
      require(ShellItemKeys.snapshot)
      var sequence = Seq.None
      var projects: LinkedHashMap<String, Project>? = null
      var threads: LinkedHashMap<String, ThreadSummary>? = null
      var olderSettled: OlderSettled? = null
      r.beginObject()
      while (true) {
        when (r.nextKey(ShellSnapshotKeys)) {
          JsonReader.END -> break
          ShellSnapshotKeys.snapshotSequence -> sequence = Seq(r.readLong())
          ShellSnapshotKeys.projects -> {
            val out = LinkedHashMap<String, Project>()
            r.beginArray()
            while (r.nextElement()) project().let { out[it.id.value] = it }
            projects = out
          }
          ShellSnapshotKeys.threads -> {
            val out = LinkedHashMap<String, ThreadSummary>()
            r.beginArray()
            while (r.nextElement()) thread(null, compact).values(null).let { out[it.id.value] = it }
            threads = out
          }
          ShellSnapshotKeys.olderSettled -> olderSettled = olderSettled()
          else -> r.skipValue()
        }
      }
      if (!sequence.isKnown) throw WireFault("shell snapshot without sequence")
      if (!compact && (projects == null || threads == null)) throw WireFault("shell snapshot without projects or threads")
      if (roots != null) return ShellStreamValue.IdentityRefresh(roots, projects?.values?.toList().orEmpty())
      return ShellStreamValue.Snapshot(sequence, RecordMap.owning(projects.orEmpty()), RecordMap.owning(threads.orEmpty()), olderSettled)
    } finally {
      ids = null
    }
  }

  private fun olderSettled(): OlderSettled? {
    val r = reader
    if (!r.isObject()) return null.also { r.skipValue() }
    var before = Timestamp.None
    var asOf = Seq.None
    val counts = LinkedHashMap<String, Int>()
    r.beginObject()
    while (true) {
      when (r.nextKey(OlderSettledKeys)) {
        JsonReader.END -> break
        OlderSettledKeys.before -> before = r.readTimestamp()
        OlderSettledKeys.asOfSequence -> asOf = Seq(r.readLong())
        OlderSettledKeys.counts -> {
          r.beginArray()
          while (r.nextElement()) {
            var projectId: String? = null
            var count = 0
            r.beginObject()
            while (true) {
              when (r.nextKey(SettledCountKeys)) {
                JsonReader.END -> break
                SettledCountKeys.projectId -> projectId = interned()
                SettledCountKeys.count -> count = r.readInt()
                else -> r.skipValue()
              }
            }
            counts[projectId ?: records.missing("olderSettled.counts.projectId")] = count
          }
        }
        else -> r.skipValue()
      }
    }
    return OlderSettled(before, asOf, counts, null, LoadState.Idle)
  }

  private fun project(): Project {
    val r = reader
    var id: String? = null
    var title: String? = null
    var workspaceRoot: String? = null
    var identity: RawJson? = null
    var identityKnown = false
    var createdAt = Timestamp.None
    var updatedAt = Timestamp.None
    r.beginObject()
    while (true) {
      when (r.nextKey(ProjectKeys)) {
        JsonReader.END -> break
        ProjectKeys.id -> id = interned()
        ProjectKeys.title -> title = r.readString()
        ProjectKeys.workspaceRoot -> workspaceRoot = interned()
        ProjectKeys.repositoryIdentity -> {
          identityKnown = true
          identity = if (r.readNull()) null else RawJson(r.readRaw())
        }
        ProjectKeys.createdAt -> createdAt = r.readTimestamp()
        ProjectKeys.updatedAt -> updatedAt = r.readTimestamp()
        else -> r.skipValue()
      }
    }
    return Project(
      id = ProjectId(id ?: records.missing("project.id")),
      title = title ?: records.missing("project.title"),
      workspaceRoot = workspaceRoot ?: records.missing("project.workspaceRoot"),
      repositoryIdentity = identity,
      identityKnown = identityKnown,
      createdAt = createdAt,
      updatedAt = updatedAt.orElse(createdAt),
    )
  }

  /** The members one shell row or patch carried, before defaults fill what it left out. */
  private inner class Row {
    var present = 0L
    var id: String? = null
    var projectId: String? = null
    var title: String? = null
    var providerInstanceId: String? = null
    var selectionInstanceId: String? = null
    var model: String? = null
    var runtimeMode: String? = null
    var interactionMode: String? = null
    var branch: String? = null
    var worktreePath: String? = null
    var lineage: Lineage? = null
    var lineageStart = ABSENT
    var latestRunId: String? = null
    var activeRunId: String? = null
    var status = RunStatus.Idle
    var blockedOnThreadWait = false
    var latestRunRequestedAt = Timestamp.None
    var latestRunStartedAt = Timestamp.None
    var latestRunCompletedAt = Timestamp.None
    var latestRunQuiet = false
    var activityRunStartedAt = Timestamp.None
    var lastError: String? = null
    var lastErrorClass: String? = null
    var pendingRequest: PendingRequest? = null
    var pendingGuestMessageCount = 0
    var preview: String? = null
    var latestUserMessageAt = Timestamp.None
    var backgroundTaskCount = 0
    var backgroundTaskNeedsUser = false
    var itemCount = 0
    var createdAt = Timestamp.None
    var updatedAt = Timestamp.None
    var archivedAt = Timestamp.None
    var settledAt = Timestamp.None
    var settledOverride: String? = null
    var unsettledAt = Timestamp.None
    var snoozedUntil = Timestamp.None
    var pinnedAt = Timestamp.None
    var pinOrderKey: String? = null
    var activeOrderKey: String? = null
    var group: ThreadGroup? = null
    var lastVisitedAt = Timestamp.None
    var deletedAt = Timestamp.None
    var compact = false

    fun has(field: ThreadField) = present and field.bit != 0L

    /** Builds the summary. A full row passes null and must name itself; a patch passes the thread it targets. */
    fun values(patchOf: ThreadId?): ThreadSummary {
      val threadId = patchOf ?: ThreadId(id ?: records.missing("thread.id"))
      if (patchOf == null && !createdAt.isPresent) records.missing("thread.createdAt")
      return ThreadSummary(
        id = threadId,
        projectId = ProjectId(projectId ?: if (patchOf == null) records.missing("thread.projectId") else ""),
        title = title ?: if (patchOf == null) records.missing("thread.title") else "",
        providerInstanceId = if (has(ThreadField.ProviderInstanceId) || patchOf != null) providerInstanceId else selectionInstanceId,
        model = model,
        runtimeMode = runtimeMode ?: "full-access",
        interactionMode = interactionMode ?: "default",
        branch = branch,
        worktreePath = worktreePath,
        lineage = lineage ?: Lineage(null, null, threadId),
        latestRunId = latestRunId?.let(::RunId),
        activeRunId = activeRunId?.let(::RunId),
        status = status,
        blockedOnThreadWait = blockedOnThreadWait,
        latestRunRequestedAt = latestRunRequestedAt,
        latestRunStartedAt = latestRunStartedAt,
        latestRunCompletedAt = latestRunCompletedAt,
        latestRunCompletedAtKnown = has(ThreadField.LatestRunCompletedAt) || compact,
        latestRunQuiet = latestRunQuiet,
        activityRunStartedAt = activityRunStartedAt,
        lastError = lastError,
        lastErrorClass = lastErrorClass,
        pendingRequest = pendingRequest,
        pendingGuestMessageCount = pendingGuestMessageCount,
        preview = preview,
        latestUserMessageAt = latestUserMessageAt,
        backgroundTaskCount = backgroundTaskCount,
        backgroundTaskNeedsUser = backgroundTaskNeedsUser,
        itemCount = itemCount,
        createdAt = createdAt,
        updatedAt = if (has(ThreadField.UpdatedAt) || patchOf != null) updatedAt else settledAt.orElse(createdAt),
        archivedAt = archivedAt,
        settledAt = settledAt,
        settledOverride = settledOverride,
        unsettledAt = unsettledAt,
        snoozedUntil = snoozedUntil,
        pinnedAt = pinnedAt,
        pinOrderKey = pinOrderKey,
        activeOrderKey = activeOrderKey,
        group = group,
        lastVisitedAt = lastVisitedAt,
        deletedAt = deletedAt,
      )
    }
  }

  /** Reads one shell row, or a patch of [patchOf]. [compact] is whether the envelope declared the compact shell form. */
  private fun thread(patchOf: ThreadId?, compact: Boolean): Row {
    val r = reader
    val row = Row()
    row.compact = compact
    r.beginObject()
    while (true) {
      when (r.nextKey(ShellThreadKeys)) {
        JsonReader.END -> break
        ShellThreadKeys.id -> row.id = interned().also { row.present = row.present or ThreadField.Id.bit }
        ShellThreadKeys.projectId -> row.projectId = interned().also { row.present = row.present or ThreadField.ProjectId.bit }
        ShellThreadKeys.title -> row.title = r.readString().also { row.present = row.present or ThreadField.Title.bit }
        ShellThreadKeys.providerInstanceId -> row.providerInstanceId = interned().also { row.present = row.present or ThreadField.ProviderInstanceId.bit }
        ShellThreadKeys.modelSelection -> {
          row.present = row.present or ThreadField.ModelSelection.bit
          row.model = null
          row.selectionInstanceId = null
          if (!r.readNull()) {
            r.beginObject()
            while (true) {
              when (r.nextKey(ModelSelectionKeys)) {
                JsonReader.END -> break
                ModelSelectionKeys.instanceId -> row.selectionInstanceId = interned()
                ModelSelectionKeys.model -> row.model = interned()
                else -> r.skipValue()
              }
            }
          }
        }
        ShellThreadKeys.runtimeMode -> row.runtimeMode = records.pooled().also { row.present = row.present or ThreadField.RuntimeMode.bit }
        ShellThreadKeys.interactionMode -> row.interactionMode = records.pooled().also { row.present = row.present or ThreadField.InteractionMode.bit }
        ShellThreadKeys.branch -> row.branch = interned().also { row.present = row.present or ThreadField.Branch.bit }
        ShellThreadKeys.worktreePath -> row.worktreePath = interned().also { row.present = row.present or ThreadField.WorktreePath.bit }
        ShellThreadKeys.lineage -> {
          row.present = row.present or ThreadField.Lineage.bit
          r.peek()
          row.lineageStart = r.pos
          r.skipValue()
        }
        ShellThreadKeys.latestRunId -> row.latestRunId = interned().also { row.present = row.present or ThreadField.LatestRunId.bit }
        ShellThreadKeys.activeRunId -> row.activeRunId = interned().also { row.present = row.present or ThreadField.ActiveRunId.bit }
        ShellThreadKeys.status -> row.status = WireTokens.runStatus.read(r).also { row.present = row.present or ThreadField.Status.bit }
        ShellThreadKeys.blockedOnThreadWait -> row.blockedOnThreadWait = r.readBoolean().also { row.present = row.present or ThreadField.BlockedOnThreadWait.bit }
        ShellThreadKeys.latestRunRequestedAt -> row.latestRunRequestedAt = r.readTimestamp().also { row.present = row.present or ThreadField.LatestRunRequestedAt.bit }
        ShellThreadKeys.latestRunStartedAt -> row.latestRunStartedAt = r.readTimestamp().also { row.present = row.present or ThreadField.LatestRunStartedAt.bit }
        ShellThreadKeys.latestRunCompletedAt -> row.latestRunCompletedAt = r.readTimestamp().also { row.present = row.present or ThreadField.LatestRunCompletedAt.bit }
        ShellThreadKeys.latestRunQuiet -> row.latestRunQuiet = r.readBoolean().also { row.present = row.present or ThreadField.LatestRunQuiet.bit }
        ShellThreadKeys.activityRunStartedAt -> row.activityRunStartedAt = r.readTimestamp().also { row.present = row.present or ThreadField.ActivityRunStartedAt.bit }
        ShellThreadKeys.lastError -> row.lastError = r.readStringOrNull().also { row.present = row.present or ThreadField.LastError.bit }
        ShellThreadKeys.lastErrorClass -> row.lastErrorClass = records.pooledOrNull().also { row.present = row.present or ThreadField.LastErrorClass.bit }
        ShellThreadKeys.pendingRuntimeRequest -> row.pendingRequest = pendingRequest().also { row.present = row.present or ThreadField.PendingRuntimeRequest.bit }
        ShellThreadKeys.pendingGuestMessageCount -> row.pendingGuestMessageCount = r.readInt().also { row.present = row.present or ThreadField.PendingGuestMessageCount.bit }
        ShellThreadKeys.latestVisibleMessage -> row.preview = preview().also { row.present = row.present or ThreadField.LatestVisibleMessage.bit }
        ShellThreadKeys.latestUserMessageAt -> row.latestUserMessageAt = r.readTimestamp().also { row.present = row.present or ThreadField.LatestUserMessageAt.bit }
        ShellThreadKeys.pendingBackgroundTasks -> {
          row.present = row.present or ThreadField.PendingBackgroundTasks.bit
          backgroundTasks(row)
        }
        ShellThreadKeys.itemCount -> row.itemCount = r.readInt().also { row.present = row.present or ThreadField.ItemCount.bit }
        ShellThreadKeys.createdAt -> row.createdAt = r.readTimestamp().also { row.present = row.present or ThreadField.CreatedAt.bit }
        ShellThreadKeys.updatedAt -> row.updatedAt = r.readTimestamp().also { row.present = row.present or ThreadField.UpdatedAt.bit }
        ShellThreadKeys.archivedAt -> row.archivedAt = r.readTimestamp().also { row.present = row.present or ThreadField.ArchivedAt.bit }
        ShellThreadKeys.settledAt -> row.settledAt = r.readTimestamp().also { row.present = row.present or ThreadField.SettledAt.bit }
        ShellThreadKeys.settledOverride -> row.settledOverride = records.pooledOrNull().also { row.present = row.present or ThreadField.SettledOverride.bit }
        ShellThreadKeys.unsettledAt -> row.unsettledAt = r.readTimestamp().also { row.present = row.present or ThreadField.UnsettledAt.bit }
        ShellThreadKeys.snoozedUntil -> row.snoozedUntil = r.readTimestamp().also { row.present = row.present or ThreadField.SnoozedUntil.bit }
        ShellThreadKeys.pinnedAt -> row.pinnedAt = r.readTimestamp().also { row.present = row.present or ThreadField.PinnedAt.bit }
        ShellThreadKeys.pinOrderKey -> row.pinOrderKey = r.readStringOrNull().also { row.present = row.present or ThreadField.PinOrderKey.bit }
        ShellThreadKeys.activeOrderKey -> row.activeOrderKey = r.readStringOrNull().also { row.present = row.present or ThreadField.ActiveOrderKey.bit }
        ShellThreadKeys.group -> row.group = group().also { row.present = row.present or ThreadField.Group.bit }
        ShellThreadKeys.lastVisitedAt -> row.lastVisitedAt = r.readTimestamp().also { row.present = row.present or ThreadField.LastVisitedAt.bit }
        ShellThreadKeys.deletedAt -> row.deletedAt = r.readTimestamp().also { row.present = row.present or ThreadField.DeletedAt.bit }
        else -> r.skipValue()
      }
    }
    if (row.lineageStart != ABSENT) {
      val resume = r.pos
      r.pos = row.lineageStart
      val self = patchOf ?: row.id?.let(::ThreadId)
      row.lineage = if (r.readNull()) null else records.lineage(self, internedOrNull)
      r.pos = resume
    }
    return row
  }

  private fun pendingRequest(): PendingRequest? {
    val r = reader
    if (!r.isObject()) return null.also { r.skipValue() }
    var id: String? = null
    var kind = ""
    var createdAt = Timestamp.None
    r.beginObject()
    while (true) {
      when (r.nextKey(PendingRequestKeys)) {
        JsonReader.END -> break
        PendingRequestKeys.id -> id = r.readStringOrNull()
        PendingRequestKeys.kind -> kind = records.pooledOrNull().orEmpty()
        PendingRequestKeys.createdAt -> createdAt = r.readTimestamp()
        else -> r.skipValue()
      }
    }
    return PendingRequest(id?.let(::RuntimeRequestId), kind, createdAt)
  }

  private fun preview(): String? {
    val r = reader
    if (!r.isObject()) return null.also { r.skipValue() }
    var text: String? = null
    r.beginObject()
    while (true) {
      when (r.nextKey(VisibleMessageKeys)) {
        JsonReader.END -> break
        VisibleMessageKeys.text -> text = r.readStringOrNull()
        else -> r.skipValue()
      }
    }
    return text?.let { if (it.length > ThreadSummary.PREVIEW_LIMIT) it.substring(0, ThreadSummary.PREVIEW_LIMIT) else it }
  }

  private fun backgroundTasks(row: Row) {
    val r = reader
    row.backgroundTaskCount = 0
    row.backgroundTaskNeedsUser = false
    if (!r.isArray()) return r.skipValue()
    r.beginArray()
    while (r.nextElement()) {
      row.backgroundTaskCount++
      if (!r.isObject()) {
        r.skipValue()
        continue
      }
      r.beginObject()
      while (true) {
        when (r.nextKey(BackgroundTaskKeys)) {
          JsonReader.END -> break
          BackgroundTaskKeys.needsUserAction -> if (r.readBoolean()) row.backgroundTaskNeedsUser = true
          else -> r.skipValue()
        }
      }
    }
  }

  private fun group(): ThreadGroup? {
    val r = reader
    if (!r.isObject()) return null.also { r.skipValue() }
    var id: String? = null
    var name: String? = null
    r.beginObject()
    while (true) {
      when (r.nextKey(GroupKeys)) {
        JsonReader.END -> break
        GroupKeys.id -> id = r.readStringOrNull()
        GroupKeys.name -> name = r.readStringOrNull()
        else -> r.skipValue()
      }
    }
    return ThreadGroup(id, name)
  }
}
