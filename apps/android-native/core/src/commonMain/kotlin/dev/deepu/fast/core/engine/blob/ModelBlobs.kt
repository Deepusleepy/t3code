package dev.deepu.fast.core.engine.blob

import dev.deepu.fast.core.EnvironmentId
import dev.deepu.fast.core.Owner
import dev.deepu.fast.core.ProjectId
import dev.deepu.fast.core.RunId
import dev.deepu.fast.core.RuntimeRequestId
import dev.deepu.fast.core.ThreadId
import dev.deepu.fast.core.domain.BackgroundTask
import dev.deepu.fast.core.domain.LoadState
import dev.deepu.fast.core.domain.ModelSelection
import dev.deepu.fast.core.domain.OlderSettled
import dev.deepu.fast.core.domain.OptIn
import dev.deepu.fast.core.domain.PendingRequest
import dev.deepu.fast.core.domain.Project
import dev.deepu.fast.core.domain.RawJson
import dev.deepu.fast.core.domain.Seq
import dev.deepu.fast.core.domain.SettledCursor
import dev.deepu.fast.core.domain.ShellState
import dev.deepu.fast.core.domain.ThreadGroup
import dev.deepu.fast.core.domain.ThreadState
import dev.deepu.fast.core.domain.ThreadSummary
import dev.deepu.fast.core.domain.decodeOptions
import dev.deepu.fast.core.domain.encodeOptions
import dev.deepu.fast.core.engine.CacheBasis
import dev.deepu.fast.core.engine.OptInSet
import dev.deepu.fast.core.outbox.RequestShown
import dev.deepu.fast.core.persist.Blob
import dev.deepu.fast.core.persist.BlobCodec
import dev.deepu.fast.core.persist.BlobFormatException
import dev.deepu.fast.core.persist.BlobReader

/**
 * The cache's blob codecs. Any change to a cache layout bumps [FORMAT], and every older blob then reads as a miss.
 * [shown] is stored with the user's decisions, not in the cache, so it has its own [SHOWN_FORMAT].
 */
object ModelBlobs {
  const val FORMAT = 19
  internal const val SHELL_FORMAT = 20
  const val SHOWN_FORMAT = 4

  val thread: BlobCodec<ThreadState> =
    object : BlobCodec<ThreadState> {
      override fun encode(value: ThreadState): Blob = ThreadBlob.encode(value, FORMAT)

      override fun decode(blob: Blob): ThreadState = ThreadBlob.decode(blob, FORMAT)
    }

  /** A request as the user saw it when deciding, stored with the decision. */
  val shown: BlobCodec<RequestShown> =
    object : BlobCodec<RequestShown> {
      override fun encode(value: RequestShown): Blob {
        val out = Out(SHOWN_BYTES, SHOWN_FORMAT)
        ThreadBlob.shown(out, value)
        return out.finish()
      }

      override fun decode(blob: Blob): RequestShown {
        val input = In(BlobReader(blob, SHOWN_FORMAT))
        return ThreadBlob.shown(input).also { input.r.end() }
      }
    }

  val shell: BlobCodec<ShellState> =
    object : BlobCodec<ShellState> {
      override fun encode(value: ShellState): Blob {
        val out = Out(SHELL_BYTES_PER_THREAD * (value.threads.size + 1), SHELL_FORMAT)
        ShellBlob.write(out, value)
        val raw = out.finish()
        val bytes = raw.shared()
        if (bytes.size !in ThreadBlob.COMPRESS_MIN_BYTES..MAX_COMPRESSED_BYTES) return raw
        val compressed = deflateBlobWithHeader(bytes, ThreadBlob.COMPRESSED_MAGIC, SHELL_FORMAT) ?: return raw
        return Blob.adopt(compressed)
      }

      override fun decode(blob: Blob): ShellState {
        val unpacked = unpackShell(blob)
        val input = In(BlobReader(unpacked, SHELL_FORMAT, FORMAT))
        return ShellBlob.read(input).also { input.r.end() }
      }
    }

  private fun unpackShell(blob: Blob): Blob {
    val bytes = blob.shared()
    if (bytes.isEmpty() || (bytes[0].toInt() and 0xFF) != ThreadBlob.COMPRESSED_MAGIC) return blob
    if (bytes.size < COMPRESSED_HEADER_BYTES) throw BlobFormatException("truncated compressed blob header")
    val foundFormat = bytes[1].toInt() and 0xFF
    if (foundFormat != SHELL_FORMAT && foundFormat != FORMAT) throw BlobFormatException("compressed shell blob format $foundFormat")
    val expectedSize =
      ((bytes[2].toInt() and 0xFF) shl 24) or
        ((bytes[3].toInt() and 0xFF) shl 16) or
        ((bytes[4].toInt() and 0xFF) shl 8) or
        (bytes[5].toInt() and 0xFF)
    if (expectedSize <= 0 || expectedSize > MAX_COMPRESSED_BYTES) throw BlobFormatException("invalid decompressed size $expectedSize")
    val bodyLength = bytes.size - COMPRESSED_HEADER_BYTES
    if (bodyLength <= 0) throw BlobFormatException("empty compressed blob")
    return Blob.adopt(inflateBlob(bytes, COMPRESSED_HEADER_BYTES, bodyLength, expectedSize))
  }

  val basis: BlobCodec<CacheBasis> =
    object : BlobCodec<CacheBasis> {
      override fun encode(value: CacheBasis): Blob {
        val out = Out(96)
        out.str(value.owner.env.value)
        out.long(value.owner.gen)
        out.str(value.serverBuild)
        out.optInt(value.migration)
        val forms = ArrayList<OptIn>()
        value.representation.forEach { forms += it }
        out.list(forms) { out.code(optIn, it) }
        out.int(value.schema)
        out.long(value.receivedAtMs)
        out.opt(value.eventLogId)
        return out.finish()
      }

      override fun decode(blob: Blob): CacheBasis {
        val input = In(BlobReader(blob, FORMAT))
        val owner = Owner(EnvironmentId(input.str()), input.long())
        val build = input.str()
        val migration = input.optInt()
        var representation = OptInSet.None
        for (form in input.list { input.code(optIn) }) representation += form
        return CacheBasis(owner, build, migration, representation, input.int(), input.long(), input.opt()).also { input.r.end() }
      }
    }

  private val optIn =
    codes(
      OptIn.ThreadCompletionMarker, OptIn.BoundedSnapshot, OptIn.PrunedOffWindowMessages, OptIn.TextDeltas, OptIn.CompactTurnItems, OptIn.DedupedBodies,
      OptIn.ThreadCompactIds, OptIn.CompactItemBodies, OptIn.DeferredWork, OptIn.DeferredTurns, OptIn.HistoryGap, OptIn.ShellCompletionMarker,
      OptIn.ShellDeltas, OptIn.CompactShell, OptIn.ShellCompactIds, OptIn.OmitOlderSettled, OptIn.OmitIdleSubagents,
    )

  private const val SHELL_BYTES_PER_THREAD = 352
  private const val SHOWN_BYTES = 512
  private const val COMPRESSED_HEADER_BYTES = 6
  private const val MAX_COMPRESSED_BYTES = 64 * 1024 * 1024
}

internal object ShellBlob {
  fun write(out: Out, state: ShellState) {
    out.records(state.projects) { project(out, it) }
    out.records(state.threads) { summary(out, it) }
    val older = state.olderSettled
    out.bool(older != null)
    if (older != null) {
      out.time(older.before)
      out.long(older.asOfSeq.value)
      out.list(older.countsByProject.entries.toList()) {
        out.id(it.key)
        out.int(it.value)
      }
      val next = older.next
      out.bool(next != null)
      if (next != null) {
        out.time(next.settledAt)
        out.optId(next.threadId?.value)
      }
    }
    out.long(state.cursor.value)
  }

  fun read(input: In): ShellState {
    val projects = input.records({ project(input) }) { it.id.value }
    val threads = input.records({ summary(input) }) { it.id.value }
    val older =
      if (input.bool()) {
        val before = input.time()
        val asOf = Seq(input.long())
        val counts = LinkedHashMap<String, Int>()
        for (entry in input.list { input.id() to input.int() }) counts[entry.first] = entry.second
        val next = if (input.bool()) SettledCursor(input.time(), input.optId()?.let(::ThreadId)) else null
        OlderSettled(before, asOf, counts, next, LoadState.Idle)
      } else null
    return ShellState(projects, threads, older, emptyMap(), Seq(input.long()))
  }

  private fun project(out: Out, project: Project) {
    out.id(project.id.value)
    out.str(project.title)
    out.str(project.workspaceRoot)
    out.opt(project.repositoryIdentity?.text)
    out.time(project.createdAt)
    out.time(project.updatedAt)
    out.time(project.archivedAt)
    out.opt(project.defaultThreadEnvMode)
    out.bool(project.defaultModelSelection != null)
    project.defaultModelSelection?.let {
      out.optId(it.instanceId)
      out.id(it.model)
      out.opt(it.options?.encodeOptions())
    }
  }

  private fun project(input: In): Project =
    Project(
      ProjectId(input.id()), input.str(), input.str(), input.opt()?.let(::RawJson), input.time(), input.time(), input.time(),
      defaultThreadEnvMode = input.opt(),
      defaultModelSelection = if (input.bool()) ModelSelection(input.optId(), input.id(), decodeOptions(input.opt())) else null,
    )

  private fun summary(out: Out, thread: ThreadSummary) {
    out.id(thread.id.value)
    out.id(thread.projectId.value)
    out.str(thread.title)
    out.optId(thread.providerInstanceId)
    out.optId(thread.model)
    out.optId(thread.selectionInstanceId)
    out.opt(thread.options?.encodeOptions())
    out.bool(thread.lastVisitedAtKnown)
    out.code(StoredCodes.runtimeMode, thread.runtimeMode)
    out.code(StoredCodes.interactionMode, thread.interactionMode)
    out.opt(thread.branch)
    out.opt(thread.worktreePath)
    ThreadBlob.lineage(out, thread.lineage)
    out.optId(thread.latestRunId?.value)
    out.optId(thread.activeRunId?.value)
    out.code(StoredCodes.runStatus, thread.status)
    out.bool(thread.blockedOnThreadWait)
    out.time(thread.latestRunRequestedAt)
    out.time(thread.latestRunStartedAt)
    out.time(thread.latestRunCompletedAt)
    out.bool(thread.latestRunCompletedAtKnown)
    out.bool(thread.latestRunQuiet)
    ThreadBlob.reference(out, thread.movedFrom)
    ThreadBlob.reference(out, thread.departedTo)
    out.time(thread.lastResultAt)
    out.int(if (thread.latestRunPermissionDenied == null) -1 else if (thread.latestRunPermissionDenied) 1 else 0)
    out.time(thread.activityRunStartedAt)
    out.int(if (thread.activityLive == null) -1 else if (thread.activityLive) 1 else 0)
    out.bool(thread.createdByProvider)
    out.opt(thread.lastError)
    out.opt(thread.lastErrorClass)
    val pending = thread.pendingRequest
    out.bool(pending != null)
    if (pending != null) {
      out.id(pending.id.value)
      out.code(StoredCodes.requestKind, pending.kind)
      out.time(pending.createdAt)
      out.bool(pending.userOnly)
      out.bool(pending.blocking)
    }
    out.int(thread.pendingGuestMessageCount)
    out.opt(thread.preview)
    out.time(thread.latestUserMessageAt)
    out.bool(thread.latestUserAuthoredMessageAt != null)
    thread.latestUserAuthoredMessageAt?.let(out::time)
    out.opt(thread.pullRequests)
    out.opt(thread.issues)
    out.int(thread.runningSubagentCount)
    out.opt(thread.limitRecovery)
    out.list(thread.backgroundTasks) { task ->
      out.str(task.id)
      out.code(StoredCodes.backgroundKind, task.kind)
      out.opt(task.label)
      out.optId(task.childThread?.value)
      out.bool(task.needsUser)
      out.time(task.needsUserAt)
      out.optId(task.nativeItemId)
    }
    out.bool(thread.backgroundTaskNeedsUser)
    out.time(thread.backgroundTaskNeedsUserAt)
    out.bool(thread.backgroundTaskHolds)
    out.int(thread.itemCount)
    out.time(thread.createdAt)
    out.time(thread.updatedAt)
    out.time(thread.archivedAt)
    out.time(thread.settledAt)
    ThreadBlob.settledOverride(out, thread.settledOverride)
    out.time(thread.unsettledAt)
    out.time(thread.snoozedUntil)
    out.time(thread.snoozedAt)
    out.time(thread.pinnedAt)
    out.opt(thread.pinOrderKey)
    out.opt(thread.activeOrderKey)
    val group = thread.group
    out.bool(group != null)
    if (group != null) {
      out.optId(group.id)
      out.opt(group.name)
    }
    out.time(thread.lastVisitedAt)
    out.time(thread.deletedAt)
    ThreadBlob.reference(out, thread.delegatedFrom)
  }

  private fun summary(input: In): ThreadSummary =
    ThreadSummary(
      id = ThreadId(input.id()),
      projectId = ProjectId(input.id()),
      title = input.str(),
      providerInstanceId = input.optId(),
      model = input.optId(),
      selectionInstanceId = input.optId(),
      options = decodeOptions(input.opt()),
      lastVisitedAtKnown = input.bool(),
      runtimeMode = input.code(StoredCodes.runtimeMode),
      interactionMode = input.code(StoredCodes.interactionMode),
      branch = input.opt(),
      worktreePath = input.opt(),
      lineage = ThreadBlob.lineage(input),
      latestRunId = input.optId()?.let(::RunId),
      activeRunId = input.optId()?.let(::RunId),
      status = input.code(StoredCodes.runStatus),
      blockedOnThreadWait = input.bool(),
      latestRunRequestedAt = input.time(),
      latestRunStartedAt = input.time(),
      latestRunCompletedAt = input.time(),
      latestRunCompletedAtKnown = input.bool(),
      latestRunQuiet = input.bool(),
      movedFrom = ThreadBlob.reference(input),
      departedTo = ThreadBlob.reference(input),
      lastResultAt = input.time(),
      latestRunPermissionDenied = input.int().let { if (it < 0) null else it == 1 },
      activityRunStartedAt = input.time(),
      activityLive = input.int().let { if (it < 0) null else it == 1 },
      createdByProvider = input.bool(),
      lastError = input.opt(),
      lastErrorClass = input.opt(),
      pendingRequest = if (input.bool()) PendingRequest(RuntimeRequestId(input.id()), input.code(StoredCodes.requestKind), input.time(), input.bool(), input.bool()) else null,
      pendingGuestMessageCount = input.int(),
      preview = input.opt(),
      latestUserMessageAt = input.time(),
      latestUserAuthoredMessageAt = if (input.bool()) input.time() else null,
      pullRequests = input.opt(),
      issues = if (input.r.version >= ModelBlobs.SHELL_FORMAT) input.opt() else null,
      runningSubagentCount = if (input.r.version >= ModelBlobs.SHELL_FORMAT) input.int() else 0,
      limitRecovery = input.opt(),
      backgroundTasks = input.list { BackgroundTask(input.str(), input.code(StoredCodes.backgroundKind), input.opt(), input.optId()?.let(::ThreadId), input.bool(), input.time(), input.optId()) },
      backgroundTaskNeedsUser = input.bool(),
      backgroundTaskNeedsUserAt = input.time(),
      backgroundTaskHolds = input.bool(),
      itemCount = input.int(),
      createdAt = input.time(),
      updatedAt = input.time(),
      archivedAt = input.time(),
      settledAt = input.time(),
      settledOverride = ThreadBlob.settledOverride(input),
      unsettledAt = input.time(),
      snoozedUntil = input.time(),
      snoozedAt = input.time(),
      pinnedAt = input.time(),
      pinOrderKey = input.opt(),
      activeOrderKey = input.opt(),
      group = if (input.bool()) ThreadGroup(input.optId(), input.opt()) else null,
      lastVisitedAt = input.time(),
      deletedAt = input.time(),
      delegatedFrom = ThreadBlob.reference(input),
    )
}
