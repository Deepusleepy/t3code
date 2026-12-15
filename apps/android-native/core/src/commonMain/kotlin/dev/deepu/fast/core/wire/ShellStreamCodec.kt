package dev.deepu.fast.core.wire

import dev.deepu.fast.core.ProjectId
import dev.deepu.fast.core.RunId
import dev.deepu.fast.core.RuntimeRequestId
import dev.deepu.fast.core.ThreadId
import dev.deepu.fast.core.domain.InteractionMode
import dev.deepu.fast.core.domain.Lineage
import dev.deepu.fast.core.domain.LoadState
import dev.deepu.fast.core.domain.OlderSettled
import dev.deepu.fast.core.domain.OptIn
import dev.deepu.fast.core.domain.PendingRequest
import dev.deepu.fast.core.domain.Project
import dev.deepu.fast.core.domain.RawJson
import dev.deepu.fast.core.domain.RecordMap
import dev.deepu.fast.core.domain.RequestKind
import dev.deepu.fast.core.domain.RunStatus
import dev.deepu.fast.core.domain.RuntimeMode
import dev.deepu.fast.core.domain.Seq
import dev.deepu.fast.core.domain.SettledOverride
import dev.deepu.fast.core.domain.ShellLocation
import dev.deepu.fast.core.domain.ShellStreamValue
import dev.deepu.fast.core.domain.ThreadField
import dev.deepu.fast.core.domain.ThreadGroup
import dev.deepu.fast.core.domain.ThreadPatch
import dev.deepu.fast.core.domain.ThreadSummary
import dev.deepu.fast.core.domain.Timestamp

internal object ShellItemKeys : KeyTable("shell value") {
  val kind = required("kind")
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

internal object ShellSnapshotKeys : KeyTable("shell snapshot") {
  val snapshotSequence = required("snapshotSequence")
  val projects = required("projects")
  val threads = required("threads")
  val olderSettled = key("olderSettled")

  init {
    skip("archivedThreads", "schemaVersion")
  }
}

internal object OlderSettledKeys : KeyTable("olderSettled") {
  val before = time("before")
  val asOfSequence = required("asOfSequence")
  val counts = required("counts")
}

internal object SettledCountKeys : KeyTable("settledCount") {
  val projectId = required("projectId")
  val count = required("count")
}

/** Required keys apply to the plain form only: a compact row leaves out values equal to their documented default. */
internal object ShellThreadKeys : KeyTable("thread") {
  val id = required("id")
  val projectId = required("projectId")
  val title = required("title")
  val providerInstanceId = required("providerInstanceId")
  val modelSelection = required("modelSelection")
  val runtimeMode = required("runtimeMode")
  val interactionMode = required("interactionMode")
  val branch = required("branch")
  val worktreePath = required("worktreePath")
  val lineage = required("lineage")
  val latestRunId = required("latestRunId")
  val activeRunId = required("activeRunId")
  val status = required("status")
  val blockedOnThreadWait = key("blockedOnThreadWait")
  val latestRunRequestedAt = key("latestRunRequestedAt")
  val latestRunStartedAt = key("latestRunStartedAt")
  val latestRunCompletedAt = key("latestRunCompletedAt")
  val latestRunQuiet = key("latestRunQuiet")
  val activityRunStartedAt = key("activityRunStartedAt")
  val lastError = key("lastError")
  val lastErrorClass = key("lastErrorClass")
  val pendingRuntimeRequest = required("pendingRuntimeRequest")
  val pendingGuestMessageCount = key("pendingGuestMessageCount")
  val latestVisibleMessage = required("latestVisibleMessage")
  val latestUserMessageAt = time("latestUserMessageAt")
  val pendingBackgroundTasks = key("pendingBackgroundTasks")
  val itemCount = required("itemCount")
  val createdAt = time("createdAt")
  val updatedAt = time("updatedAt")
  val archivedAt = time("archivedAt")
  val settledAt = time("settledAt")
  val settledOverride = required("settledOverride")
  val unsettledAt = key("unsettledAt")
  val snoozedUntil = key("snoozedUntil")
  val pinnedAt = key("pinnedAt")
  val pinOrderKey = key("pinOrderKey")
  val activeOrderKey = key("activeOrderKey")
  val group = key("group")
  val lastVisitedAt = key("lastVisitedAt")
  val deletedAt = time("deletedAt")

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

internal object PendingRequestKeys : KeyTable("pendingRuntimeRequest") {
  val id = required("id")
  val kind = required("kind")
  val createdAt = time("createdAt")

  init {
    skip("blocking", "userOnly")
  }
}

internal object VisibleMessageKeys : KeyTable("latestVisibleMessage") {
  val text = required("text")

  init {
    skip("id", "role", "updatedAt")
  }
}

internal object BackgroundTaskKeys : KeyTable("backgroundTask") {
  val needsUserAction = key("needsUserAction")

  init {
    skip(
      "awaited", "childThreadId", "command", "description", "itemId", "kind", "nativeItemId", "needsUserActionAt", "parentTaskId",
      "providerInstanceId", "runId", "sourceThreadId", "taskId",
    )
  }
}

internal object GroupKeys : KeyTable("group") {
  val id = required("id")
  val name = required("name")
}

internal object ProjectKeys : KeyTable("project") {
  val id = required("id")
  val title = required("title")
  val workspaceRoot = required("workspaceRoot")
  val repositoryIdentity = key("repositoryIdentity")
  val createdAt = time("createdAt")
  val updatedAt = time("updatedAt")

  init {
    skip(
      "archivedAt", "autoPull", "defaultModelSelection", "defaultThreadEnvMode", "faviconPath", "hasCustomTitle", "pinnedAt",
      "projectIcon", "scripts", "trackedFolders",
    )
  }
}

internal val locations = Tokens(ShellLocation.Unknown, "active" to ShellLocation.Active, "archive" to ShellLocation.Archive)

/**
 * Decodes one `subscribeShell` stream. The compact shell form needs no flag here: a field the host
 * left out reads as the default the host documents, so compact and full rows decode to the same summary.
 */
class ShellStreamCodec {
  private val reader = JsonReader()
  private val pool = StringPool(1024)
  private val records = RecordReader(reader, pool, null)
  private val members = IntArray(ShellItemKeys.read.size)
  private var ids: Array<String?>? = null
  private val internedOrNull: () -> String? = { interned() }

  /** Decodes the stream value in `text[start, end)`. Throws [WireFault] when a known record is malformed. */
  fun decode(text: String, start: Int = 0, end: Int = text.length): ShellStreamValue {
    val r = reader
    r.reset(text, start, end)
    try {
      val value = value()
      r.expectEnd()
      return value
    } finally {
      ids = null
      r.release()
    }
  }

  /**
   * Decodes each element of the chunk `values` array in `text[start, end)` and hands it to [emit] in
   * order. Values before a malformed one are emitted before the [WireFault] is thrown.
   */
  fun decodeValues(text: String, start: Int, end: Int, emit: (ShellStreamValue) -> Unit) {
    val r = reader
    r.reset(text, start, end)
    try {
      r.beginArray()
      while (r.nextElement()) emit(value())
      r.expectEnd()
    } finally {
      ids = null
      r.release()
    }
  }

  private fun value(): ShellStreamValue {
    val r = reader
    r.peek()
    val start = r.pos
    r.beginObject()
    val first = r.nextKey(ShellItemKeys)
    if (first == ShellItemKeys.kind) {
      return when (r.readToken(ShellItemKinds)) {
        ShellItemKinds.snapshot -> snapshotAfterKind()
        ShellItemKinds.threadUpdated -> threadUpdatedStream()
        ShellItemKinds.threadPatched -> threadPatchedStream()
        ShellItemKinds.threadRemoved -> threadRemovedStream()
        ShellItemKinds.projectUpdated -> projectUpdatedStream()
        ShellItemKinds.projectRemoved -> projectRemovedStream()
        ShellItemKinds.cursor -> cursorStream()
        ShellItemKinds.synchronized -> synchronizedStream()
        ShellItemKinds.snapshotRequired -> snapshotRequiredStream()
        else -> throw WireFault("unknown shell stream kind")
      }
    }
    r.pos = start
    return indexedValue()
  }

  private fun indexedValue(): ShellStreamValue {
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
          ShellStreamValue.ThreadUpdated(sequence, location, thread(null, compact).summary(compact))
        }
        ShellItemKinds.threadPatched -> {
          val sequence = sequence()
          val location = location()
          require(ShellItemKeys.threadId)
          val threadId = ThreadId(r.readString())
          require(ShellItemKeys.patch)
          ShellStreamValue.ThreadPatched(sequence, location, threadId, thread(threadId, compact = false))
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
        ShellItemKinds.synchronized -> ShellStreamValue.Synchronized(if (seek(ShellItemKeys.throughSequence) && !r.readNull()) Seq(r.readCount()) else Seq.None)
        ShellItemKinds.snapshotRequired -> ShellStreamValue.SnapshotRequired
        else -> throw WireFault("unknown shell stream kind")
      }
    r.pos = resume
    return value
  }

  private fun snapshotAfterKind(): ShellStreamValue {
    val r = reader
    members.fill(ABSENT)
    r.indexRemainingMembers(ShellItemKeys, members)
    val resume = r.pos
    val value = snapshot()
    r.pos = resume
    return value
  }

  private fun threadUpdatedStream(): ShellStreamValue.ThreadUpdated {
    val r = reader
    var sequence = Seq.None
    var location: ShellLocation? = null
    var compact = false
    var row: Row? = null
    var lineageStart = ABSENT
    while (true) {
      when (r.nextKey(ShellItemKeys)) {
        JsonReader.END -> break
        ShellItemKeys.sequence -> sequence = Seq(r.readCount())
        ShellItemKeys.location -> location = locations.readFrom(r)
        ShellItemKeys.compactShell -> compact = r.readBoolean()
        ShellItemKeys.thread -> {
          val parsed = readRowMembers(null)
          row = parsed
          lineageStart = parsed.lineageStart
        }
        else -> r.skipValue()
      }
    }
    if (!sequence.isKnown) throw WireFault("shell value without sequence")
    val loc = location ?: throw WireFault("shell value without location")
    val parsed = row ?: throw WireFault("shell value without thread")
    if (lineageStart != ABSENT) {
      val resume = r.pos
      r.pos = lineageStart
      parsed.lineage = if (r.readNull()) null else records.lineage(parsed.id?.let(::ThreadId), if (compact) CompactLineageKeys else LineageKeys, internedOrNull)
      r.pos = resume
    }
    return ShellStreamValue.ThreadUpdated(sequence, loc, parsed.summary(compact))
  }

  private fun threadPatchedStream(): ShellStreamValue.ThreadPatched {
    val r = reader
    var sequence = Seq.None
    var location: ShellLocation? = null
    var threadId: ThreadId? = null
    var row: Row? = null
    var lineageStart = ABSENT
    while (true) {
      when (r.nextKey(ShellItemKeys)) {
        JsonReader.END -> break
        ShellItemKeys.sequence -> sequence = Seq(r.readCount())
        ShellItemKeys.location -> location = locations.readFrom(r)
        ShellItemKeys.threadId -> threadId = ThreadId(r.readString())
        ShellItemKeys.patch -> {
          val parsed = readRowMembers(threadId)
          row = parsed
          lineageStart = parsed.lineageStart
        }
        else -> r.skipValue()
      }
    }
    if (!sequence.isKnown) throw WireFault("shell value without sequence")
    val loc = location ?: throw WireFault("shell value without location")
    val id = threadId ?: throw WireFault("shell value without threadId")
    val parsed = row ?: throw WireFault("shell value without patch")
    parsed.patchOf = id
    if (lineageStart != ABSENT) {
      val resume = r.pos
      r.pos = lineageStart
      parsed.lineage = if (r.readNull()) null else records.lineage(id, LineageKeys, internedOrNull)
      r.pos = resume
    }
    return ShellStreamValue.ThreadPatched(sequence, loc, id, parsed)
  }

  private fun threadRemovedStream(): ShellStreamValue.ThreadRemoved {
    val r = reader
    var sequence = Seq.None
    var location: ShellLocation? = null
    var threadId: ThreadId? = null
    while (true) {
      when (r.nextKey(ShellItemKeys)) {
        JsonReader.END -> break
        ShellItemKeys.sequence -> sequence = Seq(r.readCount())
        ShellItemKeys.location -> location = locations.readFrom(r)
        ShellItemKeys.threadId -> threadId = ThreadId(r.readString())
        else -> r.skipValue()
      }
    }
    if (!sequence.isKnown) throw WireFault("shell value without sequence")
    val loc = location ?: throw WireFault("shell value without location")
    val id = threadId ?: throw WireFault("shell value without threadId")
    return ShellStreamValue.ThreadRemoved(sequence, loc, id)
  }

  private fun projectUpdatedStream(): ShellStreamValue.ProjectUpdated {
    val r = reader
    var sequence = Seq.None
    var project: Project? = null
    while (true) {
      when (r.nextKey(ShellItemKeys)) {
        JsonReader.END -> break
        ShellItemKeys.sequence -> sequence = Seq(r.readCount())
        ShellItemKeys.project -> project = project()
        else -> r.skipValue()
      }
    }
    if (!sequence.isKnown) throw WireFault("shell value without sequence")
    return ShellStreamValue.ProjectUpdated(sequence, project ?: throw WireFault("shell value without project"))
  }

  private fun projectRemovedStream(): ShellStreamValue.ProjectRemoved {
    val r = reader
    var sequence = Seq.None
    var projectId: ProjectId? = null
    while (true) {
      when (r.nextKey(ShellItemKeys)) {
        JsonReader.END -> break
        ShellItemKeys.sequence -> sequence = Seq(r.readCount())
        ShellItemKeys.projectId -> projectId = ProjectId(r.readString())
        else -> r.skipValue()
      }
    }
    if (!sequence.isKnown) throw WireFault("shell value without sequence")
    return ShellStreamValue.ProjectRemoved(sequence, projectId ?: throw WireFault("shell value without projectId"))
  }

  private fun cursorStream(): ShellStreamValue.Cursor {
    val r = reader
    var sequence = Seq.None
    while (true) {
      when (r.nextKey(ShellItemKeys)) {
        JsonReader.END -> break
        ShellItemKeys.sequence -> sequence = Seq(r.readCount())
        else -> r.skipValue()
      }
    }
    if (!sequence.isKnown) throw WireFault("shell value without sequence")
    return ShellStreamValue.Cursor(sequence)
  }

  private fun synchronizedStream(): ShellStreamValue.Synchronized {
    val r = reader
    var through = Seq.None
    while (true) {
      when (r.nextKey(ShellItemKeys)) {
        JsonReader.END -> break
        ShellItemKeys.throughSequence -> if (!r.readNull()) through = Seq(r.readCount())
        else -> r.skipValue()
      }
    }
    return ShellStreamValue.Synchronized(through)
  }

  private fun snapshotRequiredStream(): ShellStreamValue.SnapshotRequired {
    val r = reader
    while (r.nextKey(ShellItemKeys) != JsonReader.END) r.skipValue()
    return ShellStreamValue.SnapshotRequired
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
    return Seq(reader.readCount())
  }

  private fun location(): ShellLocation {
    require(ShellItemKeys.location)
    return locations.readFrom(reader)
  }

  private fun interned(): String? {
    val r = reader
    if (r.readNull()) return null
    if (!r.isNumber()) return r.readPooled(records.pool)
    val table = ids ?: throw WireFault("string index without an id table", OptIn.ShellCompactIds)
    val index = r.readCount()
    if (index >= table.size) throw WireFault("string index $index outside the table", OptIn.ShellCompactIds)
    return table[index.toInt()] ?: throw WireFault("id table entry $index is not a string", OptIn.ShellCompactIds)
  }

  private fun snapshot(): ShellStreamValue {
    val r = reader
    val compact = seek(ShellItemKeys.compactShell) && r.readBoolean()
    ids = if (seek(ShellItemKeys.ids) && r.isArray()) RecordReader.idTable(r) else null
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
          ShellSnapshotKeys.snapshotSequence -> sequence = Seq(r.readCount())
          ShellSnapshotKeys.projects -> {
            val out = LinkedHashMap<String, Project>()
            r.beginArray()
            while (r.nextElement()) project().let { out[it.id.value] = it }
            projects = out
          }
          ShellSnapshotKeys.threads -> {
            val out = LinkedHashMap<String, ThreadSummary>()
            r.beginArray()
            while (r.nextElement()) thread(null, compact).summary(compact).let { out[it.id.value] = it }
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
    if (r.readNull()) return null
    var before = Timestamp.None
    var asOf = Seq.None
    val counts = LinkedHashMap<String, Int>()
    r.readMembers(OlderSettledKeys) { key ->
      when (key) {
        OlderSettledKeys.before -> before = r.readTimestamp()
        OlderSettledKeys.asOfSequence -> asOf = Seq(r.readCount())
        OlderSettledKeys.counts -> {
          r.beginArray()
          while (r.nextElement()) {
            var projectId = ""
            var count = 0
            r.readMembers(SettledCountKeys) { member ->
              when (member) {
                SettledCountKeys.projectId -> projectId = interned() ?: r.fail("null project id")
                SettledCountKeys.count -> count = r.readIndex()
              }
            }
            counts[projectId] = count
          }
        }
      }
    }
    return OlderSettled(before, asOf, counts, null, LoadState.Idle)
  }

  private fun project(): Project {
    val r = reader
    var id = ""
    var title = ""
    var workspaceRoot = ""
    var identity: RawJson? = null
    var createdAt = Timestamp.None
    var updatedAt = Timestamp.None
    r.readMembers(ProjectKeys) { key ->
      when (key) {
        ProjectKeys.id -> id = interned() ?: r.fail("null project id")
        ProjectKeys.title -> title = r.readString()
        ProjectKeys.workspaceRoot -> workspaceRoot = interned() ?: r.fail("null workspace root")
        ProjectKeys.repositoryIdentity -> identity = if (r.readNull()) null else RawJson(r.readRaw())
        ProjectKeys.createdAt -> createdAt = r.readTimestamp()
        ProjectKeys.updatedAt -> updatedAt = r.readTimestamp()
      }
    }
    return Project(ProjectId(id), title, workspaceRoot, identity, createdAt, updatedAt.orElse(createdAt))
  }

  /**
   * The members one shell row or patch carried. A full row becomes a [ThreadSummary] with the
   * documented defaults filled in; a patch applies only what it carried to the held summary.
   */
  private inner class Row(var patchOf: ThreadId?) : ThreadPatch {
    var present = 0L
    var seen = 0L
    var lineageStart = ABSENT
    var id: String? = null
    var selectionInstanceId: String? = null
    var projectId: String? = null
    var title: String? = null
    var providerInstanceId: String? = null
    var runtimeMode: RuntimeMode = RuntimeMode.FullAccess
    var interactionMode: InteractionMode = InteractionMode.Default
    var branch: String? = null
    var worktreePath: String? = null
    var lineage: Lineage? = null
    var latestRunId: RunId? = null
    var activeRunId: RunId? = null
    var status: RunStatus = RunStatus.Idle
    var blockedOnThreadWait: Boolean = false
    var latestRunRequestedAt: Timestamp = Timestamp.None
    var latestRunStartedAt: Timestamp = Timestamp.None
    var latestRunCompletedAt: Timestamp = Timestamp.None
    var latestRunQuiet: Boolean = false
    var activityRunStartedAt: Timestamp = Timestamp.None
    var lastError: String? = null
    var lastErrorClass: String? = null
    var pendingRequest: PendingRequest? = null
    var pendingGuestMessageCount: Int = 0
    var preview: String? = null
    var latestUserMessageAt: Timestamp = Timestamp.None
    var itemCount: Int = 0
    var createdAt: Timestamp = Timestamp.None
    var updatedAt: Timestamp = Timestamp.None
    var archivedAt: Timestamp = Timestamp.None
    var settledAt: Timestamp = Timestamp.None
    var settledOverride: SettledOverride? = null
    var unsettledAt: Timestamp = Timestamp.None
    var snoozedUntil: Timestamp = Timestamp.None
    var pinnedAt: Timestamp = Timestamp.None
    var pinOrderKey: String? = null
    var activeOrderKey: String? = null
    var group: ThreadGroup? = null
    var lastVisitedAt: Timestamp = Timestamp.None
    var deletedAt: Timestamp = Timestamp.None
    var model: String? = null
    var backgroundTaskCount = 0
    var backgroundTaskNeedsUser = false

    override fun has(field: ThreadField) = present and field.bit != 0L

    fun summary(compact: Boolean): ThreadSummary {
      if (!compact) ShellThreadKeys.checkRequired(seen)
      val threadId = ThreadId(id ?: records.missing("thread.id"))
      if (!createdAt.isPresent) records.missing("thread.createdAt")
      return ThreadSummary(
        id = threadId,
        projectId = ProjectId(projectId ?: records.missing("thread.projectId")),
        title = title ?: records.missing("thread.title"),
        providerInstanceId = if (has(ThreadField.ProviderInstanceId)) providerInstanceId else selectionInstanceId,
        model = model,
        runtimeMode = runtimeMode,
        interactionMode = interactionMode,
        branch = branch,
        worktreePath = worktreePath,
        lineage = lineage ?: Lineage(null, null, threadId),
        latestRunId = latestRunId,
        activeRunId = activeRunId,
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
        updatedAt = if (has(ThreadField.UpdatedAt)) updatedAt else settledAt.orElse(createdAt),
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

    override fun applyTo(base: ThreadSummary): ThreadSummary =
      base.copy(
        projectId = projectId?.takeIf { has(ThreadField.ProjectId) }?.let(::ProjectId) ?: base.projectId,
        title = title?.takeIf { has(ThreadField.Title) } ?: base.title,
        lineage = lineage?.takeIf { has(ThreadField.Lineage) } ?: base.lineage,
        providerInstanceId = if (has(ThreadField.ProviderInstanceId)) providerInstanceId else base.providerInstanceId,
        model = if (has(ThreadField.ModelSelection)) model else base.model,
        runtimeMode = if (has(ThreadField.RuntimeMode)) runtimeMode else base.runtimeMode,
        interactionMode = if (has(ThreadField.InteractionMode)) interactionMode else base.interactionMode,
        branch = if (has(ThreadField.Branch)) branch else base.branch,
        worktreePath = if (has(ThreadField.WorktreePath)) worktreePath else base.worktreePath,
        latestRunId = if (has(ThreadField.LatestRunId)) latestRunId else base.latestRunId,
        activeRunId = if (has(ThreadField.ActiveRunId)) activeRunId else base.activeRunId,
        status = if (has(ThreadField.Status)) status else base.status,
        blockedOnThreadWait = if (has(ThreadField.BlockedOnThreadWait)) blockedOnThreadWait else base.blockedOnThreadWait,
        latestRunRequestedAt = if (has(ThreadField.LatestRunRequestedAt)) latestRunRequestedAt else base.latestRunRequestedAt,
        latestRunStartedAt = if (has(ThreadField.LatestRunStartedAt)) latestRunStartedAt else base.latestRunStartedAt,
        latestRunCompletedAt = if (has(ThreadField.LatestRunCompletedAt)) latestRunCompletedAt else base.latestRunCompletedAt,
        latestRunQuiet = if (has(ThreadField.LatestRunQuiet)) latestRunQuiet else base.latestRunQuiet,
        activityRunStartedAt = if (has(ThreadField.ActivityRunStartedAt)) activityRunStartedAt else base.activityRunStartedAt,
        lastError = if (has(ThreadField.LastError)) lastError else base.lastError,
        lastErrorClass = if (has(ThreadField.LastErrorClass)) lastErrorClass else base.lastErrorClass,
        pendingRequest = if (has(ThreadField.PendingRuntimeRequest)) pendingRequest else base.pendingRequest,
        pendingGuestMessageCount = if (has(ThreadField.PendingGuestMessageCount)) pendingGuestMessageCount else base.pendingGuestMessageCount,
        preview = if (has(ThreadField.LatestVisibleMessage)) preview else base.preview,
        latestUserMessageAt = if (has(ThreadField.LatestUserMessageAt)) latestUserMessageAt else base.latestUserMessageAt,
        backgroundTaskCount = if (has(ThreadField.PendingBackgroundTasks)) backgroundTaskCount else base.backgroundTaskCount,
        backgroundTaskNeedsUser = if (has(ThreadField.PendingBackgroundTasks)) backgroundTaskNeedsUser else base.backgroundTaskNeedsUser,
        itemCount = if (has(ThreadField.ItemCount)) itemCount else base.itemCount,
        createdAt = if (has(ThreadField.CreatedAt)) createdAt else base.createdAt,
        updatedAt = if (has(ThreadField.UpdatedAt)) updatedAt else base.updatedAt,
        archivedAt = if (has(ThreadField.ArchivedAt)) archivedAt else base.archivedAt,
        settledAt = if (has(ThreadField.SettledAt)) settledAt else base.settledAt,
        settledOverride = if (has(ThreadField.SettledOverride)) settledOverride else base.settledOverride,
        unsettledAt = if (has(ThreadField.UnsettledAt)) unsettledAt else base.unsettledAt,
        snoozedUntil = if (has(ThreadField.SnoozedUntil)) snoozedUntil else base.snoozedUntil,
        pinnedAt = if (has(ThreadField.PinnedAt)) pinnedAt else base.pinnedAt,
        pinOrderKey = if (has(ThreadField.PinOrderKey)) pinOrderKey else base.pinOrderKey,
        activeOrderKey = if (has(ThreadField.ActiveOrderKey)) activeOrderKey else base.activeOrderKey,
        group = if (has(ThreadField.Group)) group else base.group,
        lastVisitedAt = if (has(ThreadField.LastVisitedAt)) lastVisitedAt else base.lastVisitedAt,
        deletedAt = if (has(ThreadField.DeletedAt)) deletedAt else base.deletedAt,
        latestRunCompletedAtKnown = has(ThreadField.LatestRunCompletedAt) || base.latestRunCompletedAtKnown,
      )

    override fun toString(): String = "ThreadPatch(${patchOf?.value}, present=${present.toString(2)})"
  }

  /** Reads one shell row, or a patch of [patchOf]. [compact] is whether the envelope declared the compact shell form. */
  private fun thread(patchOf: ThreadId?, compact: Boolean): Row {
    val row = readRowMembers(patchOf)
    if (row.lineageStart != ABSENT) {
      val r = reader
      val resume = r.pos
      r.pos = row.lineageStart
      val self = patchOf ?: row.id?.let(::ThreadId)
      row.lineage = if (r.readNull()) null else records.lineage(self, if (compact) CompactLineageKeys else LineageKeys, internedOrNull)
      r.pos = resume
    }
    return row
  }

  private fun readRowMembers(patchOf: ThreadId?): Row {
    val r = reader
    val row = Row(patchOf)
    r.beginObject()
    while (true) {
      val key = r.nextKey(ShellThreadKeys)
      if (key == JsonReader.END) break
      if (key < 0) {
        r.skipValue()
        continue
      }
      row.seen = row.seen or (1L shl key)
      val field =
        when (key) {
          ShellThreadKeys.id -> ThreadField.Id.also { row.id = interned() ?: r.fail("null thread id") }
          ShellThreadKeys.projectId -> ThreadField.ProjectId.also { row.projectId = interned() ?: r.fail("null project id") }
          ShellThreadKeys.title -> ThreadField.Title.also { row.title = r.readString() }
          ShellThreadKeys.providerInstanceId -> ThreadField.ProviderInstanceId.also { row.providerInstanceId = interned() }
          ShellThreadKeys.modelSelection -> ThreadField.ModelSelection.also { modelSelection(row) }
          ShellThreadKeys.runtimeMode -> ThreadField.RuntimeMode.also { row.runtimeMode = WireTokens.runtimeMode.readFrom(r) }
          ShellThreadKeys.interactionMode -> ThreadField.InteractionMode.also { row.interactionMode = WireTokens.interactionMode.readFrom(r) }
          ShellThreadKeys.branch -> ThreadField.Branch.also { row.branch = interned() }
          ShellThreadKeys.worktreePath -> ThreadField.WorktreePath.also { row.worktreePath = interned() }
          ShellThreadKeys.lineage ->
            ThreadField.Lineage.also {
              r.peek()
              row.lineageStart = r.pos
              r.skipValue()
            }
          ShellThreadKeys.latestRunId -> ThreadField.LatestRunId.also { row.latestRunId = interned()?.let(::RunId) }
          ShellThreadKeys.activeRunId -> ThreadField.ActiveRunId.also { row.activeRunId = interned()?.let(::RunId) }
          ShellThreadKeys.status -> ThreadField.Status.also { row.status = WireTokens.runStatus.readFrom(r) }
          ShellThreadKeys.blockedOnThreadWait -> ThreadField.BlockedOnThreadWait.also { row.blockedOnThreadWait = r.readBoolean() }
          ShellThreadKeys.latestRunRequestedAt -> ThreadField.LatestRunRequestedAt.also { row.latestRunRequestedAt = r.readTimestamp() }
          ShellThreadKeys.latestRunStartedAt -> ThreadField.LatestRunStartedAt.also { row.latestRunStartedAt = r.readTimestamp() }
          ShellThreadKeys.latestRunCompletedAt -> ThreadField.LatestRunCompletedAt.also { row.latestRunCompletedAt = r.readTimestamp() }
          ShellThreadKeys.latestRunQuiet -> ThreadField.LatestRunQuiet.also { row.latestRunQuiet = r.readBoolean() }
          ShellThreadKeys.activityRunStartedAt -> ThreadField.ActivityRunStartedAt.also { row.activityRunStartedAt = r.readTimestamp() }
          ShellThreadKeys.lastError -> ThreadField.LastError.also { row.lastError = r.readStringOrNull() }
          ShellThreadKeys.lastErrorClass -> ThreadField.LastErrorClass.also { row.lastErrorClass = records.pooledOrNull() }
          ShellThreadKeys.pendingRuntimeRequest -> ThreadField.PendingRuntimeRequest.also { row.pendingRequest = pendingRequest() }
          ShellThreadKeys.pendingGuestMessageCount -> ThreadField.PendingGuestMessageCount.also { row.pendingGuestMessageCount = r.readIndex() }
          ShellThreadKeys.latestVisibleMessage -> ThreadField.LatestVisibleMessage.also { row.preview = preview() }
          ShellThreadKeys.latestUserMessageAt -> ThreadField.LatestUserMessageAt.also { row.latestUserMessageAt = r.readTimestamp() }
          ShellThreadKeys.pendingBackgroundTasks -> ThreadField.PendingBackgroundTasks.also { backgroundTasks(row) }
          ShellThreadKeys.itemCount -> ThreadField.ItemCount.also { row.itemCount = r.readIndex() }
          ShellThreadKeys.createdAt -> ThreadField.CreatedAt.also { row.createdAt = r.readTimestamp() }
          ShellThreadKeys.updatedAt -> ThreadField.UpdatedAt.also { row.updatedAt = r.readTimestamp() }
          ShellThreadKeys.archivedAt -> ThreadField.ArchivedAt.also { row.archivedAt = r.readTimestamp() }
          ShellThreadKeys.settledAt -> ThreadField.SettledAt.also { row.settledAt = r.readTimestamp() }
          ShellThreadKeys.settledOverride -> ThreadField.SettledOverride.also { row.settledOverride = WireTokens.settledOverride.readOrNull(r) }
          ShellThreadKeys.unsettledAt -> ThreadField.UnsettledAt.also { row.unsettledAt = r.readTimestamp() }
          ShellThreadKeys.snoozedUntil -> ThreadField.SnoozedUntil.also { row.snoozedUntil = r.readTimestamp() }
          ShellThreadKeys.pinnedAt -> ThreadField.PinnedAt.also { row.pinnedAt = r.readTimestamp() }
          ShellThreadKeys.pinOrderKey -> ThreadField.PinOrderKey.also { row.pinOrderKey = r.readStringOrNull() }
          ShellThreadKeys.activeOrderKey -> ThreadField.ActiveOrderKey.also { row.activeOrderKey = r.readStringOrNull() }
          ShellThreadKeys.group -> ThreadField.Group.also { row.group = group() }
          ShellThreadKeys.lastVisitedAt -> ThreadField.LastVisitedAt.also { row.lastVisitedAt = r.readTimestamp() }
          else -> ThreadField.DeletedAt.also { row.deletedAt = r.readTimestamp() }
        }
      row.present = row.present or field.bit
    }
    return row
  }

  private fun modelSelection(row: Row) {
    val r = reader
    row.model = null
    row.selectionInstanceId = null
    if (r.readNull()) return
    r.readMembers(ModelSelectionKeys) { key ->
      when (key) {
        ModelSelectionKeys.instanceId -> row.selectionInstanceId = interned()
        ModelSelectionKeys.model -> row.model = interned()
      }
    }
  }

  private fun pendingRequest(): PendingRequest? {
    val r = reader
    if (r.readNull()) return null
    var id = ""
    var kind = RequestKind.Unknown
    var createdAt = Timestamp.None
    r.readMembers(PendingRequestKeys) { key ->
      when (key) {
        PendingRequestKeys.id -> id = interned() ?: r.fail("null request id")
        PendingRequestKeys.kind -> kind = WireTokens.requestKind.readFrom(r)
        PendingRequestKeys.createdAt -> createdAt = r.readTimestamp()
      }
    }
    return PendingRequest(RuntimeRequestId(id), kind, createdAt)
  }

  private fun preview(): String? {
    val r = reader
    if (r.readNull()) return null
    var text: String? = null
    r.readMembers(VisibleMessageKeys) { text = r.readString() }
    return text?.let { if (it.length > ThreadSummary.PREVIEW_LIMIT) it.substring(0, ThreadSummary.PREVIEW_LIMIT) else it }
  }

  private fun backgroundTasks(row: Row) {
    val r = reader
    row.backgroundTaskCount = 0
    row.backgroundTaskNeedsUser = false
    r.beginArray()
    while (r.nextElement()) {
      row.backgroundTaskCount++
      r.readMembers(BackgroundTaskKeys) { if (!r.readNull() && r.readBoolean()) row.backgroundTaskNeedsUser = true }
    }
  }

  private fun group(): ThreadGroup? {
    val r = reader
    if (r.readNull()) return null
    var id: String? = null
    var name: String? = null
    r.readMembers(GroupKeys) { key ->
      when (key) {
        GroupKeys.id -> id = r.readStringOrNull()
        GroupKeys.name -> name = r.readStringOrNull()
      }
    }
    return ThreadGroup(id, name)
  }
}
