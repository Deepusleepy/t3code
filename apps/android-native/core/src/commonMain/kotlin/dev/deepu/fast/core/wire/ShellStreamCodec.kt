package dev.deepu.fast.core.wire

import dev.deepu.fast.core.EnvironmentId
import dev.deepu.fast.core.ProjectId
import dev.deepu.fast.core.RunId
import dev.deepu.fast.core.RuntimeRequestId
import dev.deepu.fast.core.ThreadId
import dev.deepu.fast.core.domain.BackgroundKind
import dev.deepu.fast.core.domain.BackgroundTask
import dev.deepu.fast.core.domain.InteractionMode
import dev.deepu.fast.core.domain.Lineage
import dev.deepu.fast.core.domain.LineageKind
import dev.deepu.fast.core.domain.LoadState
import dev.deepu.fast.core.domain.ModelOption
import dev.deepu.fast.core.domain.ModelSelection
import dev.deepu.fast.core.domain.OlderSettled
import dev.deepu.fast.core.domain.OlderSettledPage
import dev.deepu.fast.core.domain.OptIn
import dev.deepu.fast.core.domain.PendingRequest
import dev.deepu.fast.core.domain.Project
import dev.deepu.fast.core.domain.RawJson
import dev.deepu.fast.core.domain.RecordMap
import dev.deepu.fast.core.domain.RequestKind
import dev.deepu.fast.core.domain.RunStatus
import dev.deepu.fast.core.domain.RuntimeMode
import dev.deepu.fast.core.domain.Seq
import dev.deepu.fast.core.domain.SettledCursor
import dev.deepu.fast.core.domain.SettledOverride
import dev.deepu.fast.core.domain.ShellLocation
import dev.deepu.fast.core.domain.ShellStreamValue
import dev.deepu.fast.core.domain.ThreadGroup
import dev.deepu.fast.core.domain.ThreadPatch
import dev.deepu.fast.core.domain.ThreadReference
import dev.deepu.fast.core.domain.ThreadSummary
import dev.deepu.fast.core.domain.Timestamp
import dev.deepu.fast.core.domain.modelOptions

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
  val eventLogId = key("eventLogId")
  val deleted = key("deleted")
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
  val eventLogId = key("eventLogId")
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

internal object OlderSettledPageKeys : KeyTable("olderSettledPage") {
  val threads = required("threads")
  val counts = required("counts")
  val snapshotSequence = required("snapshotSequence")
  val compactShell = key("compactShell")
  val ids = key("ids")
}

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
  val movedFrom = key("movedFrom")
  val handoff = key("handoff")
  val lastResultAt = key("lastResultAt")
  val latestRunPermissionDenied = key("latestRunPermissionDenied")
  val activityRunStartedAt = key("activityRunStartedAt")
  val lastError = key("lastError")
  val lastErrorClass = key("lastErrorClass")
  val pendingRuntimeRequest = required("pendingRuntimeRequest")
  val pendingGuestMessageCount = key("pendingGuestMessageCount")
  val latestVisibleMessage = required("latestVisibleMessage")
  val latestUserAuthoredMessageAt = key("latestUserAuthoredMessageAt")
  val pullRequests = key("pullRequests")
  val limitRecovery = key("limitRecovery")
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
  val snoozedAt = key("snoozedAt")
  val pinnedAt = key("pinnedAt")
  val pinOrderKey = key("pinOrderKey")
  val activeOrderKey = key("activeOrderKey")
  val group = key("group")
  val lastVisitedAt = key("lastVisitedAt")
  val deletedAt = time("deletedAt")
  val delegatedFrom = key("delegatedFrom")
  val creationSource = required("creationSource")
  val activityRunStatus = key("activityRunStatus")
  val issues = key("issues")
  val runningSubagentCount = key("runningSubagentCount")

  init {
    skip(
      "activeOrderAt", "activeProviderThreadId", "autoSettleDisabledAt", "branchPullRequest", "createdBy", "forkedFrom", "goal", "handoffBlocked", "hasActionableProposedPlan", "historyOrigin",
      "lastErrorCode", "lastTitleRegeneration", "latestRunBackgroundWake", "latestRunStopRequested",
      "linkOrigin", "linkedPullRequest", "opens", "providerInstanceHistory",
      "tags", "titleRegeneration", "toolOverrides", "usageLimitResetAt", "visibleItemCount", "workflowRun",
    )
  }
}

internal object PendingRequestKeys : KeyTable("pendingRuntimeRequest") {
  val id = required("id")
  val kind = required("kind")
  val createdAt = time("createdAt")
  val userOnly = key("userOnly")
  val blocking = key("blocking")
}

internal object VisibleMessageKeys : KeyTable("latestVisibleMessage") {
  val text = required("text")

  init {
    skip("id", "role", "updatedAt")
  }
}

internal object BackgroundTaskKeys : KeyTable("backgroundTask") {
  val needsUserAction = key("needsUserAction")
  val needsUserActionAt = key("needsUserActionAt")
  val awaited = key("awaited")
  val kind = key("kind")
  val childThreadId = key("childThreadId")
  val taskId = required("taskId")
  val nativeItemId = key("nativeItemId")
  val description = key("description")
  val command = key("command")

  init {
    skip("itemId", "parentTaskId", "providerInstanceId", "runId", "sourceThreadId")
  }
}

internal object GroupKeys : KeyTable("group") {
  val id = required("id")
  val name = required("name")

  init {
    skip("icon")
  }
}

internal object ProjectKeys : KeyTable("project") {
  val id = required("id")
  val title = required("title")
  val workspaceRoot = required("workspaceRoot")
  val defaultModelSelection = time("defaultModelSelection")
  val defaultThreadEnvMode = key("defaultThreadEnvMode")
  val repositoryIdentity = key("repositoryIdentity")
  val createdAt = time("createdAt")
  val updatedAt = time("updatedAt")
  val archivedAt = key("archivedAt")

  init {
    skip(
      "autoPull", "faviconPath", "hasCustomTitle", "pinnedAt",
      "projectIcon", "scripts", "trackedFolders",
    )
  }
}

internal val locations = Tokens(ShellLocation.Unknown, "active" to ShellLocation.Active, "archive" to ShellLocation.Archive)

private object CompactShellKey : KeyTable("shell value") {
  init {
    key("compactShell")
  }
}

/**
 * Decodes one `subscribeShell` stream. The compact shell form needs no flag here: a field the host
 * left out reads as the default the host documents, so compact and full rows decode to the same summary.
 */
class ShellStreamCodec {
  private val reader = JsonReader()
  private val pool = StringPool(1024)
  private val records = RecordReader(reader, pool, null)
  private var ids: Array<String?>? = null
  private val internedOrNull: () -> String? = { interned() }
  private val scratchRow = Row()

  /** Decodes the stream value in `text[start, end)`. Throws [WireFault] when a known record is malformed. */
  fun decode(text: String, start: Int = 0, end: Int = text.length): ShellStreamValue = whole(text, start, end) { value() }

  /**
   * Decodes each element of the chunk `values` array in `text[start, end)` and hands it to [emit] in
   * order. Values before a malformed one are emitted before the [WireFault] is thrown.
   */
  fun decodeValues(text: String, start: Int, end: Int, emit: (ShellStreamValue) -> Unit) =
    whole(text, start, end) { r ->
      r.beginArray()
      while (r.nextElement()) emit(value())
    }

  private inline fun <T> whole(text: String, start: Int, end: Int, read: (JsonReader) -> T): T {
    val r = reader
    r.reset(text, start, end)
    try {
      return read(r).also { r.expectEnd() }
    } finally {
      ids = null
      r.release()
    }
  }

  private fun value(): ShellStreamValue {
    val r = reader
    var kind = ABSENT
    r.prescan(KindKey) {
      kind = r.readToken(ShellItemKinds)
      true
    }
    return when {
      kind == ABSENT -> records.missing("shell value kind")
      kind < 0 -> throw WireFault("unknown shell stream kind")
      kind == ShellItemKinds.snapshot -> snapshot()
      else -> change(kind)
    }
  }

  private fun change(kind: Int): ShellStreamValue {
    val r = reader
    var compact = false
    if (kind == ShellItemKinds.threadUpdated) {
      r.prescan(CompactShellKey) {
        compact = r.readBoolean()
        true
      }
    }
    var sequence = Seq.None
    var log: String? = null
    var deleted = false
    var through = Seq.None
    var location: ShellLocation? = null
    var threadId: ThreadId? = null
    var row: Row? = null
    var project: Project? = null
    var projectId: ProjectId? = null
    val namesThread = kind == ShellItemKinds.threadPatched || kind == ShellItemKinds.threadRemoved
    r.beginObject()
    while (true) {
      when (r.nextKey(ShellItemKeys)) {
        JsonReader.END -> break
        ShellItemKeys.eventLogId if kind == ShellItemKinds.synchronized -> log = r.readStringOrNull()
        ShellItemKeys.deleted if kind == ShellItemKinds.threadRemoved -> deleted = r.readBoolean()
        ShellItemKeys.sequence -> sequence = Seq(r.readCount())
        ShellItemKeys.throughSequence if kind == ShellItemKinds.synchronized -> if (!r.readNull()) through = Seq(r.readCount())
        ShellItemKeys.location if namesThread || kind == ShellItemKinds.threadUpdated -> location = locations.readFrom(r)
        ShellItemKeys.threadId if namesThread -> threadId = ThreadId(r.readString())
        ShellItemKeys.thread if kind == ShellItemKinds.threadUpdated -> row = thread(compact)
        ShellItemKeys.patch if kind == ShellItemKinds.threadPatched -> row = readRow(Row(), LineageKeys)
        ShellItemKeys.project if kind == ShellItemKinds.projectUpdated -> project = project()
        ShellItemKeys.projectId if kind == ShellItemKinds.projectRemoved -> projectId = ProjectId(r.readString())
        else -> r.skipValue()
      }
    }
    if (kind == ShellItemKinds.synchronized) return ShellStreamValue.Synchronized(through, log)
    if (kind == ShellItemKinds.snapshotRequired) return ShellStreamValue.SnapshotRequired
    if (!sequence.isKnown) records.missing("shell value sequence")
    return when (kind) {
      ShellItemKinds.threadUpdated ->
        ShellStreamValue.ThreadUpdated(sequence, location ?: records.missing("shell value location"), (row ?: records.missing("shell value thread")).summary(compact))
      ShellItemKinds.threadPatched -> {
        val patch = row ?: records.missing("shell value patch")
        patch.patchOf = threadId
        ShellStreamValue.ThreadPatched(sequence, location ?: records.missing("shell value location"), threadId ?: records.missing("shell value threadId"), patch)
      }
      ShellItemKinds.threadRemoved ->
        ShellStreamValue.ThreadRemoved(sequence, location ?: records.missing("shell value location"), threadId ?: records.missing("shell value threadId"), deleted)
      ShellItemKinds.projectUpdated -> ShellStreamValue.ProjectUpdated(sequence, project ?: records.missing("shell value project"))
      ShellItemKinds.projectRemoved -> ShellStreamValue.ProjectRemoved(sequence, projectId ?: records.missing("shell value projectId"))
      else -> ShellStreamValue.Cursor(sequence)
    }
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

  /** Whether the object at the reader is compact. Keeps the id table it carries for the rows inside. */
  private fun compactWithIds(keys: KeyTable, compactShell: Int, idTable: Int): Boolean {
    val r = reader
    var compact = false
    r.prescan(keys) { key ->
      when (key) {
        compactShell -> compact = r.readBoolean()
        idTable -> if (r.isArray()) ids = RecordReader.idTable(r)
      }
      false
    }
    return compact
  }

  private fun snapshot(): ShellStreamValue {
    val r = reader
    val compact = compactWithIds(ShellItemKeys, ShellItemKeys.compactShell, ShellItemKeys.ids)
    var roots: List<String>? = null
    var snapshot: ShellStreamValue.Snapshot? = null
    r.beginObject()
    while (true) {
      when (r.nextKey(ShellItemKeys)) {
        JsonReader.END -> break
        ShellItemKeys.resolvedRepositoryIdentityRoots -> roots = records.strings()
        ShellItemKeys.snapshot -> snapshot = container(compact)
        else -> r.skipValue()
      }
    }
    ids = null
    val value = snapshot ?: records.missing("shell value snapshot")
    return roots?.let { ShellStreamValue.IdentityRefresh(it, buildList { value.projects.forEach(::add) }) } ?: value
  }

  /** Decodes the archived shell snapshot reply in `text[start, end)`: one snapshot container, compact when it says so. */
  fun decodeArchived(text: String, start: Int = 0, end: Int = text.length): ShellStreamValue.Snapshot =
    whole(text, start, end) { container(compactWithIds(ShellItemKeys, ShellItemKeys.compactShell, ShellItemKeys.ids)) }

  /** Decodes an `orchestration.getOlderSettledThreads` reply in `text[start, end)`. */
  fun decodeOlderSettledPage(text: String, start: Int = 0, end: Int = text.length): OlderSettledPage =
    whole(text, start, end) { r ->
      val compact = compactWithIds(OlderSettledPageKeys, OlderSettledPageKeys.compactShell, OlderSettledPageKeys.ids)
      val threads = ArrayList<ThreadSummary>()
      val counts = LinkedHashMap<String, Int>()
      var sequence = Seq.None
      r.beginObject()
      while (true) {
        when (r.nextKey(OlderSettledPageKeys)) {
          JsonReader.END -> break
          OlderSettledPageKeys.threads -> {
            r.beginArray()
            while (r.nextElement()) threads.add(thread(compact).summary(compact))
          }
          OlderSettledPageKeys.counts -> readCounts(counts)
          OlderSettledPageKeys.snapshotSequence -> sequence = Seq(r.readCount())
          else -> r.skipValue()
        }
      }
      if (!sequence.isKnown) records.missing("older settled page snapshotSequence")
      OlderSettledPage(threads, counts)
    }

  private fun container(compact: Boolean): ShellStreamValue.Snapshot {
    val r = reader
    var sequence = Seq.None
    var projects: RecordMap<Project>? = null
    var threads: RecordMap<ThreadSummary>? = null
    var log: String? = null
    var olderSettled: OlderSettled? = null
    r.beginObject()
    while (true) {
      when (r.nextKey(ShellSnapshotKeys)) {
        JsonReader.END -> break
        ShellSnapshotKeys.eventLogId -> log = r.readStringOrNull()
        ShellSnapshotKeys.snapshotSequence -> sequence = Seq(r.readCount())
        ShellSnapshotKeys.projects -> {
          val out = RecordMap.Builder<Project>(8)
          r.beginArray()
          while (r.nextElement()) project().let { out.put(it.id.value, it) }
          projects = out.build()
        }
        ShellSnapshotKeys.threads -> {
          val out = RecordMap.Builder<ThreadSummary>(64)
          r.beginArray()
          while (r.nextElement()) thread(compact).summary(compact).let { out.put(it.id.value, it) }
          threads = out.build()
        }
        ShellSnapshotKeys.olderSettled -> olderSettled = olderSettled()
        else -> r.skipValue()
      }
    }
    if (!sequence.isKnown) records.missing("shell snapshot sequence")
    if (!compact && (projects == null || threads == null)) records.missing("shell snapshot projects or threads")
    return ShellStreamValue.Snapshot(sequence, projects ?: RecordMap.empty(), threads ?: RecordMap.empty(), olderSettled, log)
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
        OlderSettledKeys.counts -> readCounts(counts)
      }
    }
    return OlderSettled(before, asOf, counts, SettledCursor(before, null), LoadState.Idle)
  }

  private fun readCounts(counts: MutableMap<String, Int>) {
    val r = reader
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

  internal fun searchRows(text: String): List<ThreadSummary> = whole(text, 0, text.length) { r ->
    r.beginArray()
    buildList {
      while (r.nextElement()) {
        if (size >= 500) r.fail("too many search rows")
        add(thread(false).summary(false))
      }
    }
  }

  private fun project(): Project {
    val r = reader
    var id = ""
    var title = ""
    var workspaceRoot = ""
    var identity: RawJson? = null
    var defaultModel: ModelSelection? = null
    var defaultEnv: String? = null
    var createdAt = Timestamp.None
    var updatedAt = Timestamp.None
    var archivedAt = Timestamp.None
    r.readMembers(ProjectKeys) { key ->
      when (key) {
        ProjectKeys.defaultModelSelection -> defaultModel = if (r.readNull()) null else records.selection(internedOrNull)
        ProjectKeys.defaultThreadEnvMode -> defaultEnv = r.readStringOrNull()
        ProjectKeys.id -> id = interned() ?: r.fail("null project id")
        ProjectKeys.title -> title = r.readString()
        ProjectKeys.workspaceRoot -> workspaceRoot = interned() ?: r.fail("null workspace root")
        ProjectKeys.repositoryIdentity -> identity = if (r.readNull()) null else RawJson(r.readRaw())
        ProjectKeys.createdAt -> createdAt = r.readTimestamp()
        ProjectKeys.updatedAt -> updatedAt = r.readTimestamp()
        ProjectKeys.archivedAt -> archivedAt = r.readTimestamp()
      }
    }
    return Project(ProjectId(id), title, workspaceRoot, identity, createdAt, updatedAt.orElse(createdAt), archivedAt, defaultModel, defaultEnv)
  }

  private inner class Row : ThreadPatch {
    var patchOf: ThreadId? = null
    var seen = 0L
    var id: String? = null
    var selectionInstanceId: String? = null
    var projectId: String? = null
    var title: String? = null
    var providerInstanceId: String? = null
    var runtimeMode: RuntimeMode = RuntimeMode.FullAccess
    var interactionMode: InteractionMode = InteractionMode.Default
    var branch: String? = null
    var worktreePath: String? = null
    var lineage: LineageRead? = null
    var latestRunId: RunId? = null
    var activeRunId: RunId? = null
    var status: RunStatus = RunStatus.Idle
    var blockedOnThreadWait: Boolean = false
    var latestRunRequestedAt: Timestamp = Timestamp.None
    var latestRunStartedAt: Timestamp = Timestamp.None
    var latestRunCompletedAt: Timestamp = Timestamp.None
    var latestRunQuiet: Boolean = false
    var movedFrom: ThreadReference? = null
    var departedTo: ThreadReference? = null
    var lastResultAt = Timestamp.None
    var latestRunPermissionDenied: Boolean? = null
    var activityRunStartedAt: Timestamp = Timestamp.None
    var activityLive: Boolean? = null
    var createdByProvider = false
    var lastError: String? = null
    var lastErrorClass: String? = null
    var pendingRequest: PendingRequest? = null
    var pendingGuestMessageCount: Int = 0
    var preview: String? = null
    var latestUserAuthoredMessageAt: Timestamp? = null
    var pullRequests: String? = null
    var issues: String? = null
    var runningSubagentCount: Int = 0
    var limitRecovery: String? = null
    var latestUserMessageAt: Timestamp = Timestamp.None
    var itemCount: Int = 0
    var createdAt: Timestamp = Timestamp.None
    var updatedAt: Timestamp = Timestamp.None
    var archivedAt: Timestamp = Timestamp.None
    var settledAt: Timestamp = Timestamp.None
    var settledOverride: SettledOverride? = null
    var unsettledAt: Timestamp = Timestamp.None
    var snoozedUntil: Timestamp = Timestamp.None
    var snoozedAt: Timestamp = Timestamp.None
    var pinnedAt: Timestamp = Timestamp.None
    var pinOrderKey: String? = null
    var activeOrderKey: String? = null
    var group: ThreadGroup? = null
    var lastVisitedAt: Timestamp = Timestamp.None
    var deletedAt: Timestamp = Timestamp.None
    var delegatedFrom: ThreadReference? = null
    var model: String? = null
    var options: List<ModelOption>? = null
    var backgroundTasks: List<BackgroundTask> = emptyList()
    var backgroundTaskNeedsUser = false
    var backgroundTaskNeedsUserAt: Timestamp = Timestamp.None
    var backgroundTaskHolds = false

    fun reset() {
      patchOf = null
      seen = 0L
      id = null
      selectionInstanceId = null
      projectId = null
      title = null
      providerInstanceId = null
      runtimeMode = RuntimeMode.FullAccess
      interactionMode = InteractionMode.Default
      branch = null
      worktreePath = null
      lineage = null
      latestRunId = null
      activeRunId = null
      status = RunStatus.Idle
      blockedOnThreadWait = false
      latestRunRequestedAt = Timestamp.None
      latestRunStartedAt = Timestamp.None
      latestRunCompletedAt = Timestamp.None
      latestRunQuiet = false
      movedFrom = null
      departedTo = null
      lastResultAt = Timestamp.None
      latestRunPermissionDenied = null
      activityRunStartedAt = Timestamp.None
      activityLive = null
      createdByProvider = false
      lastError = null
      lastErrorClass = null
      pendingRequest = null
      pendingGuestMessageCount = 0
      preview = null
      latestUserAuthoredMessageAt = null
      pullRequests = null
      issues = null
      runningSubagentCount = 0
      limitRecovery = null
      latestUserMessageAt = Timestamp.None
      itemCount = 0
      createdAt = Timestamp.None
      updatedAt = Timestamp.None
      archivedAt = Timestamp.None
      settledAt = Timestamp.None
      settledOverride = null
      unsettledAt = Timestamp.None
      snoozedUntil = Timestamp.None
      snoozedAt = Timestamp.None
      pinnedAt = Timestamp.None
      pinOrderKey = null
      activeOrderKey = null
      group = null
      lastVisitedAt = Timestamp.None
      deletedAt = Timestamp.None
      delegatedFrom = null
      model = null
      options = null
      backgroundTasks = emptyList()
      backgroundTaskNeedsUser = false
      backgroundTaskNeedsUserAt = Timestamp.None
      backgroundTaskHolds = false
    }

    private fun has(key: Int) = seen and (1L shl key) != 0L

    fun summary(compact: Boolean): ThreadSummary {
      if (!compact) ShellThreadKeys.checkRequired(seen)
      val threadId = ThreadId(id ?: records.missing("thread.id"))
      if (!createdAt.isPresent) records.missing("thread.createdAt")
      return ThreadSummary(
        id = threadId,
        projectId = ProjectId(projectId ?: records.missing("thread.projectId")),
        title = title ?: records.missing("thread.title"),
        providerInstanceId = if (has(ShellThreadKeys.providerInstanceId)) providerInstanceId else selectionInstanceId,
        model = model,
        options = options,
        selectionInstanceId = selectionInstanceId,
        lastVisitedAtKnown = has(ShellThreadKeys.lastVisitedAt) || compact,
        runtimeMode = runtimeMode,
        interactionMode = interactionMode,
        branch = branch,
        worktreePath = worktreePath,
        lineage = lineage?.rootedAt(threadId) ?: Lineage(null, threadId, LineageKind.Listed),
        latestRunId = latestRunId,
        activeRunId = activeRunId,
        status = status,
        blockedOnThreadWait = blockedOnThreadWait,
        latestRunRequestedAt = latestRunRequestedAt,
        latestRunStartedAt = latestRunStartedAt,
        latestRunCompletedAt = latestRunCompletedAt,
        latestRunCompletedAtKnown = has(ShellThreadKeys.latestRunCompletedAt) || compact,
        latestRunQuiet = latestRunQuiet,
        movedFrom = movedFrom,
        departedTo = departedTo,
        lastResultAt = lastResultAt,
        latestRunPermissionDenied = latestRunPermissionDenied,
        activityRunStartedAt = activityRunStartedAt,
        activityLive = activityLive,
        lastError = lastError,
        lastErrorClass = lastErrorClass,
        pendingRequest = pendingRequest,
        pendingGuestMessageCount = pendingGuestMessageCount,
        preview = preview,
        latestUserAuthoredMessageAt = latestUserAuthoredMessageAt,
        pullRequests = pullRequests,
        issues = issues,
        runningSubagentCount = runningSubagentCount,
        limitRecovery = limitRecovery,
        latestUserMessageAt = latestUserMessageAt,
        backgroundTasks = backgroundTasks,
        backgroundTaskNeedsUser = backgroundTaskNeedsUser,
        backgroundTaskNeedsUserAt = backgroundTaskNeedsUserAt,
        backgroundTaskHolds = backgroundTaskHolds,
        itemCount = itemCount,
        createdAt = createdAt,
        updatedAt = if (has(ShellThreadKeys.updatedAt)) updatedAt else settledAt.orElse(createdAt),
        archivedAt = archivedAt,
        settledAt = settledAt,
        settledOverride = settledOverride,
        unsettledAt = unsettledAt,
        snoozedUntil = snoozedUntil,
        snoozedAt = snoozedAt,
        pinnedAt = pinnedAt,
        pinOrderKey = pinOrderKey,
        activeOrderKey = activeOrderKey,
        group = group,
        lastVisitedAt = lastVisitedAt,
        deletedAt = deletedAt,
        delegatedFrom = delegatedFrom,
        createdByProvider = createdByProvider,
      )
    }

    override fun archivedAtOr(previous: Timestamp): Timestamp = if (has(ShellThreadKeys.archivedAt)) archivedAt else previous

    override fun applyTo(base: ThreadSummary): ThreadSummary =
      base.copy(
        projectId = projectId?.takeIf { has(ShellThreadKeys.projectId) }?.let(::ProjectId) ?: base.projectId,
        title = title?.takeIf { has(ShellThreadKeys.title) } ?: base.title,
        lineage = lineage?.takeIf { has(ShellThreadKeys.lineage) }?.rootedAt(patchOf) ?: base.lineage,
        providerInstanceId = if (has(ShellThreadKeys.providerInstanceId)) providerInstanceId else base.providerInstanceId,
        options = if (has(ShellThreadKeys.modelSelection)) options else base.options,
        selectionInstanceId = if (has(ShellThreadKeys.modelSelection)) selectionInstanceId else base.selectionInstanceId,
        lastVisitedAtKnown = has(ShellThreadKeys.lastVisitedAt) || base.lastVisitedAtKnown,
        model = if (has(ShellThreadKeys.modelSelection)) model else base.model,
        runtimeMode = if (has(ShellThreadKeys.runtimeMode)) runtimeMode else base.runtimeMode,
        interactionMode = if (has(ShellThreadKeys.interactionMode)) interactionMode else base.interactionMode,
        branch = if (has(ShellThreadKeys.branch)) branch else base.branch,
        worktreePath = if (has(ShellThreadKeys.worktreePath)) worktreePath else base.worktreePath,
        latestRunId = if (has(ShellThreadKeys.latestRunId)) latestRunId else base.latestRunId,
        activeRunId = if (has(ShellThreadKeys.activeRunId)) activeRunId else base.activeRunId,
        status = if (has(ShellThreadKeys.status)) status else base.status,
        blockedOnThreadWait = if (has(ShellThreadKeys.blockedOnThreadWait)) blockedOnThreadWait else base.blockedOnThreadWait,
        latestRunRequestedAt = if (has(ShellThreadKeys.latestRunRequestedAt)) latestRunRequestedAt else base.latestRunRequestedAt,
        latestRunStartedAt = if (has(ShellThreadKeys.latestRunStartedAt)) latestRunStartedAt else base.latestRunStartedAt,
        latestRunCompletedAt = if (has(ShellThreadKeys.latestRunCompletedAt)) latestRunCompletedAt else base.latestRunCompletedAt,
        movedFrom = if (has(ShellThreadKeys.movedFrom)) movedFrom else base.movedFrom,
        departedTo = if (has(ShellThreadKeys.handoff)) departedTo else base.departedTo,
        lastResultAt = if (has(ShellThreadKeys.lastResultAt)) lastResultAt else base.lastResultAt,
        latestRunPermissionDenied = if (has(ShellThreadKeys.latestRunPermissionDenied)) latestRunPermissionDenied else base.latestRunPermissionDenied,
        latestRunQuiet = if (has(ShellThreadKeys.latestRunQuiet)) latestRunQuiet else base.latestRunQuiet,
        activityRunStartedAt = if (has(ShellThreadKeys.activityRunStartedAt)) activityRunStartedAt else base.activityRunStartedAt,
        activityLive = if (has(ShellThreadKeys.activityRunStatus)) activityLive else base.activityLive,
        createdByProvider = if (has(ShellThreadKeys.creationSource)) createdByProvider else base.createdByProvider,
        lastError = if (has(ShellThreadKeys.lastError)) lastError else base.lastError,
        lastErrorClass = if (has(ShellThreadKeys.lastErrorClass)) lastErrorClass else base.lastErrorClass,
        pendingRequest = if (has(ShellThreadKeys.pendingRuntimeRequest)) pendingRequest else base.pendingRequest,
        pendingGuestMessageCount = if (has(ShellThreadKeys.pendingGuestMessageCount)) pendingGuestMessageCount else base.pendingGuestMessageCount,
        preview = if (has(ShellThreadKeys.latestVisibleMessage)) preview else base.preview,
        latestUserAuthoredMessageAt = if (has(ShellThreadKeys.latestUserAuthoredMessageAt)) latestUserAuthoredMessageAt else base.latestUserAuthoredMessageAt,
        limitRecovery = if (has(ShellThreadKeys.limitRecovery)) limitRecovery else base.limitRecovery,
        pullRequests = if (has(ShellThreadKeys.pullRequests)) pullRequests else base.pullRequests,
        issues = if (has(ShellThreadKeys.issues)) issues else base.issues,
        runningSubagentCount = if (has(ShellThreadKeys.runningSubagentCount)) runningSubagentCount else base.runningSubagentCount,
        latestUserMessageAt = if (has(ShellThreadKeys.latestUserMessageAt)) latestUserMessageAt else base.latestUserMessageAt,
        backgroundTasks = if (has(ShellThreadKeys.pendingBackgroundTasks)) backgroundTasks else base.backgroundTasks,
        backgroundTaskNeedsUser = if (has(ShellThreadKeys.pendingBackgroundTasks)) backgroundTaskNeedsUser else base.backgroundTaskNeedsUser,
        backgroundTaskNeedsUserAt = if (has(ShellThreadKeys.pendingBackgroundTasks)) backgroundTaskNeedsUserAt else base.backgroundTaskNeedsUserAt,
        backgroundTaskHolds = if (has(ShellThreadKeys.pendingBackgroundTasks)) backgroundTaskHolds else base.backgroundTaskHolds,
        itemCount = if (has(ShellThreadKeys.itemCount)) itemCount else base.itemCount,
        createdAt = if (has(ShellThreadKeys.createdAt)) createdAt else base.createdAt,
        updatedAt = if (has(ShellThreadKeys.updatedAt)) updatedAt else base.updatedAt,
        archivedAt = archivedAtOr(base.archivedAt),
        settledAt = if (has(ShellThreadKeys.settledAt)) settledAt else base.settledAt,
        settledOverride = if (has(ShellThreadKeys.settledOverride)) settledOverride else base.settledOverride,
        unsettledAt = if (has(ShellThreadKeys.unsettledAt)) unsettledAt else base.unsettledAt,
        snoozedUntil = if (has(ShellThreadKeys.snoozedUntil)) snoozedUntil else base.snoozedUntil,
        snoozedAt = if (has(ShellThreadKeys.snoozedAt)) snoozedAt else base.snoozedAt,
        pinnedAt = if (has(ShellThreadKeys.pinnedAt)) pinnedAt else base.pinnedAt,
        pinOrderKey = if (has(ShellThreadKeys.pinOrderKey)) pinOrderKey else base.pinOrderKey,
        activeOrderKey = if (has(ShellThreadKeys.activeOrderKey)) activeOrderKey else base.activeOrderKey,
        group = if (has(ShellThreadKeys.group)) group else base.group,
        lastVisitedAt = if (has(ShellThreadKeys.lastVisitedAt)) lastVisitedAt else base.lastVisitedAt,
        deletedAt = if (has(ShellThreadKeys.deletedAt)) deletedAt else base.deletedAt,
        delegatedFrom = if (has(ShellThreadKeys.delegatedFrom)) delegatedFrom else base.delegatedFrom,
        latestRunCompletedAtKnown = has(ShellThreadKeys.latestRunCompletedAt) || base.latestRunCompletedAtKnown,
      )

    override fun toString(): String = "ThreadPatch(${patchOf?.value}, seen=${seen.toString(2)})"
  }

  private fun thread(compact: Boolean): Row {
    scratchRow.reset()
    return readRow(scratchRow, if (compact) CompactLineageKeys else LineageKeys)
  }

  private fun readRow(row: Row, lineageKeys: KeyTable): Row {
    val r = reader
    r.beginObject()
    while (true) {
      val key = r.nextKey(ShellThreadKeys)
      if (key == JsonReader.END) break
      if (key < 0) {
        r.skipValue()
        continue
      }
      row.seen = row.seen or (1L shl key)
      when (key) {
        ShellThreadKeys.id -> row.id = interned() ?: r.fail("null thread id")
        ShellThreadKeys.projectId -> row.projectId = interned() ?: r.fail("null project id")
        ShellThreadKeys.title -> row.title = r.readString()
        ShellThreadKeys.providerInstanceId -> row.providerInstanceId = interned()
        ShellThreadKeys.modelSelection -> modelSelection(row)
        ShellThreadKeys.runtimeMode -> row.runtimeMode = WireTokens.runtimeMode.readFrom(r)
        ShellThreadKeys.interactionMode -> row.interactionMode = WireTokens.interactionMode.readFrom(r)
        ShellThreadKeys.branch -> row.branch = interned()
        ShellThreadKeys.worktreePath -> row.worktreePath = interned()
        ShellThreadKeys.lineage -> row.lineage = if (r.readNull()) null else records.lineage(lineageKeys, internedOrNull)
        ShellThreadKeys.latestRunId -> row.latestRunId = interned()?.let(::RunId)
        ShellThreadKeys.activeRunId -> row.activeRunId = interned()?.let(::RunId)
        ShellThreadKeys.status -> row.status = WireTokens.runStatus.readFrom(r)
        ShellThreadKeys.blockedOnThreadWait -> if (!r.readNull()) row.blockedOnThreadWait = r.readBoolean()
        ShellThreadKeys.latestRunRequestedAt -> row.latestRunRequestedAt = r.readTimestamp()
        ShellThreadKeys.latestRunStartedAt -> row.latestRunStartedAt = r.readTimestamp()
        ShellThreadKeys.latestRunCompletedAt -> row.latestRunCompletedAt = r.readTimestamp()
        ShellThreadKeys.movedFrom -> row.movedFrom = records.reference(internedOrNull)
        ShellThreadKeys.handoff -> row.departedTo = departedTo()
        ShellThreadKeys.lastResultAt -> row.lastResultAt = r.readTimestamp()
        ShellThreadKeys.latestRunPermissionDenied -> row.latestRunPermissionDenied = if (r.readNull()) null else r.readBoolean()
        ShellThreadKeys.latestRunQuiet -> if (!r.readNull()) row.latestRunQuiet = r.readBoolean()
        ShellThreadKeys.activityRunStartedAt -> row.activityRunStartedAt = r.readTimestamp()
        ShellThreadKeys.lastError -> row.lastError = r.readStringOrNull()
        ShellThreadKeys.lastErrorClass -> row.lastErrorClass = records.pooledOrNull()
        ShellThreadKeys.pendingRuntimeRequest -> row.pendingRequest = pendingRequest()
        ShellThreadKeys.pendingGuestMessageCount -> if (!r.readNull()) row.pendingGuestMessageCount = r.readIndex()
        ShellThreadKeys.latestVisibleMessage -> row.preview = preview()
        ShellThreadKeys.latestUserAuthoredMessageAt -> row.latestUserAuthoredMessageAt = when {
          r.readNull() -> Timestamp.None
          r.isString() -> r.readTimestamp()
          else -> null.also { r.skipValue() }
        }
        ShellThreadKeys.limitRecovery -> row.limitRecovery = if (r.readNull()) null else r.readRaw()
        ShellThreadKeys.pullRequests -> row.pullRequests = if (r.isArray()) r.readRaw().takeUnless { it == "[]" } else null.also { r.skipValue() }
        ShellThreadKeys.issues -> row.issues = if (r.isArray()) r.readRaw().takeUnless { it == "[]" } else null.also { r.skipValue() }
        ShellThreadKeys.runningSubagentCount -> if (!r.readNull()) row.runningSubagentCount = r.readIndex()
        ShellThreadKeys.latestUserMessageAt -> row.latestUserMessageAt = r.readTimestamp()
        ShellThreadKeys.pendingBackgroundTasks -> backgroundTasks(row)
        ShellThreadKeys.itemCount -> row.itemCount = r.readIndex()
        ShellThreadKeys.createdAt -> row.createdAt = r.readTimestamp()
        ShellThreadKeys.updatedAt -> row.updatedAt = r.readTimestamp()
        ShellThreadKeys.archivedAt -> row.archivedAt = r.readTimestamp()
        ShellThreadKeys.settledAt -> row.settledAt = r.readTimestamp()
        ShellThreadKeys.settledOverride -> row.settledOverride = WireTokens.settledOverride.readOrNull(r)
        ShellThreadKeys.unsettledAt -> row.unsettledAt = r.readTimestamp()
        ShellThreadKeys.snoozedUntil -> row.snoozedUntil = r.readTimestamp()
        ShellThreadKeys.snoozedAt -> row.snoozedAt = r.readTimestamp()
        ShellThreadKeys.pinnedAt -> row.pinnedAt = r.readTimestamp()
        ShellThreadKeys.pinOrderKey -> row.pinOrderKey = r.readStringOrNull()
        ShellThreadKeys.activeOrderKey -> row.activeOrderKey = r.readStringOrNull()
        ShellThreadKeys.group -> row.group = group()
        ShellThreadKeys.lastVisitedAt -> row.lastVisitedAt = r.readTimestamp()
        ShellThreadKeys.creationSource -> row.createdByProvider = WireTokens.byProvider.readFrom(r)
        ShellThreadKeys.activityRunStatus -> row.activityLive = WireTokens.liveActivity.readOrNull(r) == true
        ShellThreadKeys.deletedAt -> row.deletedAt = r.readTimestamp()
        ShellThreadKeys.delegatedFrom -> row.delegatedFrom = records.reference(internedOrNull)
      }
    }
    return row
  }

  private fun modelSelection(row: Row) {
    val r = reader
    row.model = null
    row.options = null
    var legacy: String? = null
    row.selectionInstanceId = null
    if (r.readNull()) return
    r.readMembers(ModelSelectionKeys) { key ->
      when (key) {
        ModelSelectionKeys.instanceId -> row.selectionInstanceId = interned()
        ModelSelectionKeys.provider -> legacy = interned()
        ModelSelectionKeys.options -> row.options = r.modelOptions()
        ModelSelectionKeys.model -> row.model = interned()
      }
    }
    if (row.selectionInstanceId == null) row.selectionInstanceId = legacy
  }

  private object HandoffKeys : KeyTable() {
    val state = key("state")
    val environment = key("environmentId")
    val thread = key("threadId")
  }

  private fun departedTo(): ThreadReference? {
    if (reader.readNull()) return null
    var departed = false
    var host: String? = null
    var thread: String? = null
    reader.readMembers(HandoffKeys) { key ->
      when (key) {
        HandoffKeys.state -> departed = reader.readString() == "departed"
        HandoffKeys.environment -> host = interned()
        HandoffKeys.thread -> thread = interned()
      }
    }
    if (!departed) return null
    return ThreadReference(ThreadId(thread ?: return null), EnvironmentId(host ?: return null), null)
  }

  private fun pendingRequest(): PendingRequest? {
    val r = reader
    if (r.readNull()) return null
    var id = ""
    var kind = RequestKind.Unknown
    var createdAt = Timestamp.None
    var userOnly = false
    var blocking = true
    r.readMembers(PendingRequestKeys) { key ->
      when (key) {
        PendingRequestKeys.id -> id = interned() ?: r.fail("null request id")
        PendingRequestKeys.kind -> kind = WireTokens.requestKind.readFrom(r)
        PendingRequestKeys.createdAt -> createdAt = r.readTimestamp()
        PendingRequestKeys.userOnly -> userOnly = !r.readNull() && r.readBoolean()
        PendingRequestKeys.blocking -> blocking = r.readNull() || r.readBoolean()
      }
    }
    return PendingRequest(RuntimeRequestId(id), kind, createdAt, userOnly, blocking || kind != RequestKind.UserInput)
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
    row.backgroundTasks = emptyList()
    row.backgroundTaskNeedsUser = false
    row.backgroundTaskNeedsUserAt = Timestamp.None
    row.backgroundTaskHolds = false
    r.beginArray()
    var tasks: ArrayList<BackgroundTask>? = null
    while (r.nextElement()) {
      var id = ""
      var description: String? = null
      var command: String? = null
      var kind = BackgroundKind.Task
      var childThread: String? = null
      var nativeItemId: String? = null
      var needsUser = false
      var needsUserAt = Timestamp.None
      var awaited = false
      r.readMembers(BackgroundTaskKeys) { key ->
        when (key) {
          BackgroundTaskKeys.needsUserAction -> if (!r.readNull() && r.readBoolean()) needsUser = true
          BackgroundTaskKeys.needsUserActionAt -> needsUserAt = r.readTimestamp()
          BackgroundTaskKeys.awaited -> awaited = !r.readNull() && r.readBoolean()
          BackgroundTaskKeys.kind -> kind = WireTokens.backgroundKind.readFrom(r)
          BackgroundTaskKeys.childThreadId -> childThread = r.readStringOrNull()
          BackgroundTaskKeys.taskId -> id = r.readString()
          BackgroundTaskKeys.nativeItemId -> nativeItemId = r.readStringOrNull()
          BackgroundTaskKeys.description -> description = r.readStringOrNull()
          BackgroundTaskKeys.command -> command = r.readStringOrNull()
        }
      }
      val leftRunning = kind == BackgroundKind.Command || kind == BackgroundKind.Monitor
      val ownThread = childThread != null
      if (id.startsWith(PULL_REQUEST_WATCH)) kind = BackgroundKind.PullRequestWatch
      val label = (description?.ifBlank { null } ?: command)?.trim()?.take(ThreadSummary.PREVIEW_LIMIT)?.ifEmpty { null }
      (tasks ?: ArrayList<BackgroundTask>().also { tasks = it }).add(BackgroundTask(id, kind, label, childThread?.let(::ThreadId), needsUser, needsUserAt, nativeItemId))
      if (awaited || !(leftRunning || ownThread)) row.backgroundTaskHolds = true
      if (needsUser) {
        row.backgroundTaskNeedsUser = true
        if (needsUserAt.isPresent) {
          val cur = row.backgroundTaskNeedsUserAt
          if (!cur.isPresent || needsUserAt.epochMs > cur.epochMs) row.backgroundTaskNeedsUserAt = needsUserAt
        }
      }
    }
    tasks?.let { row.backgroundTasks = it }
  }

  private companion object {
    const val PULL_REQUEST_WATCH = "pull-request-watch:"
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
