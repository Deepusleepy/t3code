package dev.deepu.fast.core.wire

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

internal object OlderSettledPageKeys : KeyTable("olderSettledPage") {
  val snapshotSequence = required("snapshotSequence")
  val threads = required("threads")
  val counts = required("counts")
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

  init {
    skip(
      "activeOrderAt", "activeProviderThreadId", "autoSettleDisabledAt", "branchPullRequest", "createdBy", "forkedFrom", "goal", "handoff", "handoffBlocked", "hasActionableProposedPlan", "historyOrigin", "issues",
      "lastErrorCode", "lastTitleRegeneration", "latestRunBackgroundWake", "latestRunStopRequested", "latestUserAuthoredMessageAt",
      "limitRecovery", "linkOrigin", "linkedPullRequest", "opens", "providerInstanceHistory", "pullRequests", "runningSubagentCount",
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
  val description = key("description")
  val command = key("command")

  init {
    skip("itemId", "nativeItemId", "parentTaskId", "providerInstanceId", "runId", "sourceThreadId")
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
  val repositoryIdentity = key("repositoryIdentity")
  val createdAt = time("createdAt")
  val updatedAt = time("updatedAt")
  val archivedAt = key("archivedAt")

  init {
    skip(
      "autoPull", "defaultModelSelection", "defaultThreadEnvMode", "faviconPath", "hasCustomTitle", "pinnedAt",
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
  private val scratchRow = Row(null)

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
    var kind = ABSENT
    r.prescan(KindKey) {
      kind = r.readToken(ShellItemKinds)
      true
    }
    return when (kind) {
      ShellItemKinds.snapshot -> snapshot()
      ShellItemKinds.threadUpdated -> threadUpdated()
      ShellItemKinds.threadPatched -> threadPatched()
      ShellItemKinds.threadRemoved -> threadRemoved()
      ShellItemKinds.projectUpdated -> projectUpdated()
      ShellItemKinds.projectRemoved -> projectRemoved()
      ShellItemKinds.cursor -> cursor()
      ShellItemKinds.synchronized -> synchronized()
      ShellItemKinds.snapshotRequired -> snapshotRequired()
      ABSENT -> throw WireFault("shell value without kind")
      else -> throw WireFault("unknown shell stream kind")
    }
  }

  private fun threadUpdated(): ShellStreamValue.ThreadUpdated {
    val r = reader
    var compact = false
    r.prescan(CompactShellKey) {
      compact = r.readBoolean()
      true
    }
    var sequence = Seq.None
    var location: ShellLocation? = null
    var row: Row? = null
    r.beginObject()
    while (true) {
      when (r.nextKey(ShellItemKeys)) {
        JsonReader.END -> break
        ShellItemKeys.sequence -> sequence = Seq(r.readCount())
        ShellItemKeys.location -> location = locations.readFrom(r)
        ShellItemKeys.thread -> row = thread(compact)
        else -> r.skipValue()
      }
    }
    if (!sequence.isKnown) throw WireFault("shell value without sequence")
    val loc = location ?: throw WireFault("shell value without location")
    val parsed = row ?: throw WireFault("shell value without thread")
    return ShellStreamValue.ThreadUpdated(sequence, loc, parsed.summary(compact))
  }

  private fun threadPatched(): ShellStreamValue.ThreadPatched {
    val r = reader
    var sequence = Seq.None
    var location: ShellLocation? = null
    var threadId: ThreadId? = null
    var row: Row? = null
    r.beginObject()
    while (true) {
      when (r.nextKey(ShellItemKeys)) {
        JsonReader.END -> break
        ShellItemKeys.sequence -> sequence = Seq(r.readCount())
        ShellItemKeys.location -> location = locations.readFrom(r)
        ShellItemKeys.threadId -> threadId = ThreadId(r.readString())
        ShellItemKeys.patch -> row = readRow(threadId, LineageKeys)
        else -> r.skipValue()
      }
    }
    if (!sequence.isKnown) throw WireFault("shell value without sequence")
    val loc = location ?: throw WireFault("shell value without location")
    val id = threadId ?: throw WireFault("shell value without threadId")
    val parsed = row ?: throw WireFault("shell value without patch")
    parsed.patchOf = id
    return ShellStreamValue.ThreadPatched(sequence, loc, id, parsed)
  }

  private fun threadRemoved(): ShellStreamValue.ThreadRemoved {
    val r = reader
    var sequence = Seq.None
    var location: ShellLocation? = null
    var threadId: ThreadId? = null
    r.beginObject()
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

  private fun projectUpdated(): ShellStreamValue.ProjectUpdated {
    val r = reader
    var sequence = Seq.None
    var project: Project? = null
    r.beginObject()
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

  private fun projectRemoved(): ShellStreamValue.ProjectRemoved {
    val r = reader
    var sequence = Seq.None
    var projectId: ProjectId? = null
    r.beginObject()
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

  private fun cursor(): ShellStreamValue.Cursor {
    val r = reader
    var sequence = Seq.None
    r.beginObject()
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

  private fun synchronized(): ShellStreamValue.Synchronized {
    val r = reader
    var through = Seq.None
    r.beginObject()
    while (true) {
      when (r.nextKey(ShellItemKeys)) {
        JsonReader.END -> break
        ShellItemKeys.throughSequence -> if (!r.readNull()) through = Seq(r.readCount())
        else -> r.skipValue()
      }
    }
    return ShellStreamValue.Synchronized(through)
  }

  private fun snapshotRequired(): ShellStreamValue.SnapshotRequired {
    val r = reader
    r.beginObject()
    while (r.nextKey(ShellItemKeys) != JsonReader.END) r.skipValue()
    return ShellStreamValue.SnapshotRequired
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
    var compact = false
    r.prescan(ShellItemKeys) { key ->
      when (key) {
        ShellItemKeys.compactShell -> compact = r.readBoolean()
        ShellItemKeys.ids -> if (r.isArray()) ids = RecordReader.idTable(r)
      }
      false
    }
    try {
      var roots: List<String>? = null
      var snapshot: Container? = null
      r.beginObject()
      while (true) {
        when (r.nextKey(ShellItemKeys)) {
          JsonReader.END -> break
          ShellItemKeys.resolvedRepositoryIdentityRoots -> roots = records.strings()
          ShellItemKeys.snapshot -> snapshot = container(compact)
          else -> r.skipValue()
        }
      }
      val read = snapshot ?: throw WireFault("shell value without snapshot")
      val value = read.value()
      roots?.let {
        val list = ArrayList<Project>(value.projects.size)
        value.projects.forEach(list::add)
        return ShellStreamValue.IdentityRefresh(it, list)
      }
      return value
    } finally {
      ids = null
    }
  }

  /** Decodes the archived shell snapshot reply in `text[start, end)`: one snapshot container, compact when it says so. */
  fun decodeArchived(text: String, start: Int = 0, end: Int = text.length): ShellStreamValue.Snapshot {
    val r = reader
    r.reset(text, start, end)
    try {
      var compact = false
      r.prescan(ShellItemKeys) { key ->
        when (key) {
          ShellItemKeys.compactShell -> compact = r.readBoolean()
          ShellItemKeys.ids -> if (r.isArray()) ids = RecordReader.idTable(r)
        }
        false
      }
      val snapshot = container(compact).value()
      r.expectEnd()
      return snapshot
    } finally {
      ids = null
      r.release()
    }
  }

  /** Decodes an `orchestration.getOlderSettledThreads` reply in `text[start, end)`. */
  fun decodeOlderSettledPage(text: String, start: Int = 0, end: Int = text.length): OlderSettledPage {
    val r = reader
    r.reset(text, start, end)
    try {
      var compact = false
      r.prescan(OlderSettledPageKeys) { key ->
        when (key) {
          OlderSettledPageKeys.compactShell -> compact = r.readBoolean()
          OlderSettledPageKeys.ids -> if (r.isArray()) ids = RecordReader.idTable(r)
        }
        false
      }
      var sequence = Seq.None
      val threads = ArrayList<ThreadSummary>()
      val counts = LinkedHashMap<String, Int>()
      r.beginObject()
      while (true) {
        when (r.nextKey(OlderSettledPageKeys)) {
          JsonReader.END -> break
          OlderSettledPageKeys.snapshotSequence -> sequence = Seq(r.readCount())
          OlderSettledPageKeys.threads -> {
            r.beginArray()
            while (r.nextElement()) threads.add(thread(compact).summary(compact))
          }
          OlderSettledPageKeys.counts -> readCounts(counts)
          else -> r.skipValue()
        }
      }
      r.expectEnd()
      if (!sequence.isKnown) throw WireFault("older settled page without snapshotSequence")
      return OlderSettledPage(sequence, threads, counts)
    } finally {
      ids = null
      r.release()
    }
  }

  private class Container(
    val compact: Boolean,
    val sequence: Seq,
    val projects: RecordMap<Project>?,
    val threads: RecordMap<ThreadSummary>?,
    val olderSettled: OlderSettled?,
  ) {
    fun value(): ShellStreamValue.Snapshot {
      if (!sequence.isKnown) throw WireFault("shell snapshot without sequence")
      if (!compact && (projects == null || threads == null)) throw WireFault("shell snapshot without projects or threads")
      return ShellStreamValue.Snapshot(sequence, projects ?: RecordMap.empty(), threads ?: RecordMap.empty(), olderSettled)
    }
  }

  private fun container(compact: Boolean): Container {
    val r = reader
    var sequence = Seq.None
    var projects: RecordMap<Project>? = null
    var threads: RecordMap<ThreadSummary>? = null
    var olderSettled: OlderSettled? = null
    r.beginObject()
    while (true) {
      when (r.nextKey(ShellSnapshotKeys)) {
        JsonReader.END -> break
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
    return Container(compact, sequence, projects, threads, olderSettled)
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

  private fun project(): Project {
    val r = reader
    var id = ""
    var title = ""
    var workspaceRoot = ""
    var identity: RawJson? = null
    var createdAt = Timestamp.None
    var updatedAt = Timestamp.None
    var archivedAt = Timestamp.None
    r.readMembers(ProjectKeys) { key ->
      when (key) {
        ProjectKeys.id -> id = interned() ?: r.fail("null project id")
        ProjectKeys.title -> title = r.readString()
        ProjectKeys.workspaceRoot -> workspaceRoot = interned() ?: r.fail("null workspace root")
        ProjectKeys.repositoryIdentity -> identity = if (r.readNull()) null else RawJson(r.readRaw())
        ProjectKeys.createdAt -> createdAt = r.readTimestamp()
        ProjectKeys.updatedAt -> updatedAt = r.readTimestamp()
        ProjectKeys.archivedAt -> archivedAt = r.readTimestamp()
      }
    }
    return Project(ProjectId(id), title, workspaceRoot, identity, createdAt, updatedAt.orElse(createdAt), archivedAt)
  }

  private inner class Row(var patchOf: ThreadId?) : ThreadPatch {
    var present = 0L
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
    var activityRunStartedAt: Timestamp = Timestamp.None
    var activityLive: Boolean? = null
    var createdByProvider = false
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
    var snoozedAt: Timestamp = Timestamp.None
    var pinnedAt: Timestamp = Timestamp.None
    var pinOrderKey: String? = null
    var activeOrderKey: String? = null
    var group: ThreadGroup? = null
    var lastVisitedAt: Timestamp = Timestamp.None
    var deletedAt: Timestamp = Timestamp.None
    var delegatedFrom: Boolean = false
    var model: String? = null
    var backgroundTasks: List<BackgroundTask> = emptyList()
    var backgroundTaskNeedsUser = false
    var backgroundTaskNeedsUserAt: Timestamp = Timestamp.None
    var backgroundTaskHolds = false

    fun reset() {
      patchOf = null
      present = 0L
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
      activityRunStartedAt = Timestamp.None
      activityLive = null
      createdByProvider = false
      lastError = null
      lastErrorClass = null
      pendingRequest = null
      pendingGuestMessageCount = 0
      preview = null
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
      delegatedFrom = false
      model = null
      backgroundTasks = emptyList()
      backgroundTaskNeedsUser = false
      backgroundTaskNeedsUserAt = Timestamp.None
      backgroundTaskHolds = false
    }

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
        lineage = lineage?.rootedAt(threadId) ?: Lineage(null, threadId, LineageKind.Listed),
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
        activityLive = activityLive,
        lastError = lastError,
        lastErrorClass = lastErrorClass,
        pendingRequest = pendingRequest,
        pendingGuestMessageCount = pendingGuestMessageCount,
        preview = preview,
        latestUserMessageAt = latestUserMessageAt,
        backgroundTasks = backgroundTasks,
        backgroundTaskNeedsUser = backgroundTaskNeedsUser,
        backgroundTaskNeedsUserAt = backgroundTaskNeedsUserAt,
        backgroundTaskHolds = backgroundTaskHolds,
        itemCount = itemCount,
        createdAt = createdAt,
        updatedAt = if (has(ThreadField.UpdatedAt)) updatedAt else settledAt.orElse(createdAt),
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

    override fun applyTo(base: ThreadSummary): ThreadSummary =
      base.copy(
        projectId = projectId?.takeIf { has(ThreadField.ProjectId) }?.let(::ProjectId) ?: base.projectId,
        title = title?.takeIf { has(ThreadField.Title) } ?: base.title,
        lineage = lineage?.takeIf { has(ThreadField.Lineage) }?.rootedAt(patchOf) ?: base.lineage,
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
        activityLive = if (has(ThreadField.ActivityRunStatus)) activityLive else base.activityLive,
        createdByProvider = if (has(ThreadField.CreationSource)) createdByProvider else base.createdByProvider,
        lastError = if (has(ThreadField.LastError)) lastError else base.lastError,
        lastErrorClass = if (has(ThreadField.LastErrorClass)) lastErrorClass else base.lastErrorClass,
        pendingRequest = if (has(ThreadField.PendingRuntimeRequest)) pendingRequest else base.pendingRequest,
        pendingGuestMessageCount = if (has(ThreadField.PendingGuestMessageCount)) pendingGuestMessageCount else base.pendingGuestMessageCount,
        preview = if (has(ThreadField.LatestVisibleMessage)) preview else base.preview,
        latestUserMessageAt = if (has(ThreadField.LatestUserMessageAt)) latestUserMessageAt else base.latestUserMessageAt,
        backgroundTasks = if (has(ThreadField.PendingBackgroundTasks)) backgroundTasks else base.backgroundTasks,
        backgroundTaskNeedsUser = if (has(ThreadField.PendingBackgroundTasks)) backgroundTaskNeedsUser else base.backgroundTaskNeedsUser,
        backgroundTaskNeedsUserAt = if (has(ThreadField.PendingBackgroundTasks)) backgroundTaskNeedsUserAt else base.backgroundTaskNeedsUserAt,
        backgroundTaskHolds = if (has(ThreadField.PendingBackgroundTasks)) backgroundTaskHolds else base.backgroundTaskHolds,
        itemCount = if (has(ThreadField.ItemCount)) itemCount else base.itemCount,
        createdAt = if (has(ThreadField.CreatedAt)) createdAt else base.createdAt,
        updatedAt = if (has(ThreadField.UpdatedAt)) updatedAt else base.updatedAt,
        archivedAt = if (has(ThreadField.ArchivedAt)) archivedAt else base.archivedAt,
        settledAt = if (has(ThreadField.SettledAt)) settledAt else base.settledAt,
        settledOverride = if (has(ThreadField.SettledOverride)) settledOverride else base.settledOverride,
        unsettledAt = if (has(ThreadField.UnsettledAt)) unsettledAt else base.unsettledAt,
        snoozedUntil = if (has(ThreadField.SnoozedUntil)) snoozedUntil else base.snoozedUntil,
        snoozedAt = if (has(ThreadField.SnoozedAt)) snoozedAt else base.snoozedAt,
        pinnedAt = if (has(ThreadField.PinnedAt)) pinnedAt else base.pinnedAt,
        pinOrderKey = if (has(ThreadField.PinOrderKey)) pinOrderKey else base.pinOrderKey,
        activeOrderKey = if (has(ThreadField.ActiveOrderKey)) activeOrderKey else base.activeOrderKey,
        group = if (has(ThreadField.Group)) group else base.group,
        lastVisitedAt = if (has(ThreadField.LastVisitedAt)) lastVisitedAt else base.lastVisitedAt,
        deletedAt = if (has(ThreadField.DeletedAt)) deletedAt else base.deletedAt,
        delegatedFrom = if (has(ThreadField.DelegatedFrom)) delegatedFrom else base.delegatedFrom,
        latestRunCompletedAtKnown = has(ThreadField.LatestRunCompletedAt) || base.latestRunCompletedAtKnown,
      )

    override fun toString(): String = "ThreadPatch(${patchOf?.value}, present=${present.toString(2)})"
  }

  private fun thread(compact: Boolean): Row {
    scratchRow.reset()
    return readRowInto(scratchRow, if (compact) CompactLineageKeys else LineageKeys)
  }

  private fun readRow(patchOf: ThreadId?, lineageKeys: KeyTable): Row = readRowInto(Row(patchOf), lineageKeys)

  private fun readRowInto(row: Row, lineageKeys: KeyTable): Row {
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
            ThreadField.Lineage.also { row.lineage = if (r.readNull()) null else records.lineage(lineageKeys, internedOrNull) }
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
          ShellThreadKeys.snoozedAt -> ThreadField.SnoozedAt.also { row.snoozedAt = r.readTimestamp() }
          ShellThreadKeys.pinnedAt -> ThreadField.PinnedAt.also { row.pinnedAt = r.readTimestamp() }
          ShellThreadKeys.pinOrderKey -> ThreadField.PinOrderKey.also { row.pinOrderKey = r.readStringOrNull() }
          ShellThreadKeys.activeOrderKey -> ThreadField.ActiveOrderKey.also { row.activeOrderKey = r.readStringOrNull() }
          ShellThreadKeys.group -> ThreadField.Group.also { row.group = group() }
          ShellThreadKeys.lastVisitedAt -> ThreadField.LastVisitedAt.also { row.lastVisitedAt = r.readTimestamp() }
          ShellThreadKeys.creationSource -> ThreadField.CreationSource.also { row.createdByProvider = WireTokens.byProvider.readFrom(r) }
          ShellThreadKeys.activityRunStatus -> ThreadField.ActivityRunStatus.also { row.activityLive = WireTokens.liveActivity.readOrNull(r) == true }
          ShellThreadKeys.deletedAt -> ThreadField.DeletedAt.also { row.deletedAt = r.readTimestamp() }
          else -> ThreadField.DelegatedFrom.also { row.delegatedFrom = if (r.readNull()) false else { r.skipValue(); true } }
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
          BackgroundTaskKeys.description -> description = r.readStringOrNull()
          BackgroundTaskKeys.command -> command = r.readStringOrNull()
        }
      }
      val leftRunning = kind == BackgroundKind.Command || kind == BackgroundKind.Monitor
      val ownThread = childThread != null
      if (id.startsWith(PULL_REQUEST_WATCH)) kind = BackgroundKind.PullRequestWatch
      val label = (description?.ifBlank { null } ?: command)?.trim()?.take(ThreadSummary.PREVIEW_LIMIT)?.ifEmpty { null }
      (tasks ?: ArrayList<BackgroundTask>().also { tasks = it }).add(BackgroundTask(id, kind, label, childThread?.let(::ThreadId), needsUser))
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
