package dev.deepu.fast.core.wire

import dev.deepu.fast.core.EnvironmentId
import dev.deepu.fast.core.RunId
import dev.deepu.fast.core.ThreadId
import dev.deepu.fast.core.domain.*
import dev.deepu.fast.core.engine.SessionIdentity
import dev.deepu.fast.core.facts.ModelFavorite
import dev.deepu.fast.core.facts.facts
import dev.deepu.fast.core.facts.readFavorites
import dev.deepu.fast.core.lane.wire.DiffReply
import dev.deepu.fast.core.lane.wire.HostConfig
import dev.deepu.fast.core.lane.wire.ProjectionSlices
import dev.deepu.fast.core.lane.wire.ResourceSample
import dev.deepu.fast.core.lane.wire.ThreadSearchReply
import dev.deepu.fast.core.lane.wire.TurnDiffReply
import dev.deepu.fast.core.lane.wire.UsageConfig

internal fun demandConfig(text: String, env: EnvironmentId, session: SessionIdentity): DemandConfig {
  val config = HostConfig.read(JsonReader(text))
  require(config.environment.environmentId == env)
  val usage = buildMap {
    for (provider in UsageConfig.read(JsonReader(text)).providers) {
      val limits = provider.usageLimits ?: continue
      val windows = limits.windows.map {
        val used = it.usedPercent.toDouble().also { percent -> require(percent in 0.0..100.0) }
        UsageWindow(it.id, it.kind, it.label, it.modelIds, it.providerIds, used, it.resetsAt)
      }
      put(provider.instanceId, UsageLimits(limits.checkedAt, limits.needsUsageAccess == true, limits.unavailable?.reason, limits.unavailable?.message, windows))
    }
  }
  return DemandConfig(config.facts(env, null, live = true, session), usage)
}

internal fun updatedFavorites(text: String): List<ModelFavorite>? {
  val r = JsonReader(text)
  var favorites: List<ModelFavorite>? = null
  r.beginObject()
  while (true) {
    when (r.nextKeyString() ?: break) {
      "favorites" -> favorites = if (r.readNull()) null else readFavorites(r.readRaw())
      else -> r.skipValue()
    }
  }
  return favorites
}

internal fun ResourceSample.resources(): HostResources {
  val volumes = buildList {
    val r = JsonReader(disks ?: return@buildList)
    r.beginArray()
    while (r.nextElement()) {
      if (size >= 512) r.fail("too many volumes")
      var mount: String? = null
      var free: Long? = null
      var total: Long? = null
      var storage = false
      var wsl = false
      r.beginObject()
      while (true) {
        when (r.nextKeyString() ?: break) {
          "mount" -> mount = r.readString()
          "freeBytes" -> free = r.readCount()
          "totalBytes" -> total = r.readCount()
          "isT3Storage" -> storage = !r.readNull() && r.readBoolean()
          "isWslDrive" -> wsl = !r.readNull() && r.readBoolean()
          else -> r.skipValue()
        }
      }
      add(HostDisk(requireNotNull(mount), requireNotNull(free), requireNotNull(total), storage, wsl))
    }
  }
  require(sampledAt >= 0 && availableMemoryBytes in 0..totalMemoryBytes)
  val cpu = cpuUtilization?.toDouble()?.also { require(it in 0.0..1.0) }
  return HostResources(sampledAt, cpu, availableMemoryBytes, totalMemoryBytes, volumes, diskFreeBytes, diskTotalBytes)
}

internal fun ProjectionSlices.details(id: ThreadId): ThreadDetails {
  require(thread.id == id.value)
  val context = providerThreads.firstOrNull { it.id == thread.activeProviderThreadId && it.appThreadId == id.value }?.contextUsage
  val todos = plans.filter { it.threadId == id && it.kind == "todo_list" && it.status == "active" }.map { plan ->
    TodoList(plan.runId, plan.reportedByRunId?.let(::RunId), plan.steps.map { PlanStep(it.id, it.text, it.status) })
  }
  return ThreadDetails(thread.activeProviderThreadId, context?.let { ContextUsage(it.usedTokens, it.maxTokens) }, todos)
}

private fun Long.index() = toInt().also { require(it >= 0 && it.toLong() == this) }

internal fun ProjectionSlices.changes(id: ThreadId): ThreadCheckpoints {
  require(thread.id == id.value)
  val turns = checkpoints.filter { it.threadId == id }.map { checkpoint ->
    val files = checkpoint.files.map { CheckpointFile(it.path, it.kind, it.additions.index(), it.deletions.index()) }
    val total = checkpoint.filesTotal?.let { FileTotals(it.count.index(), it.additions.index(), it.deletions.index()) }
    TurnCheckpoint(checkpoint.id, checkpoint.scopeId, checkpoint.runId, checkpoint.appRunOrdinal, checkpoint.status, checkpoint.ref, files, total)
  }
  return ThreadCheckpoints(turns, checkpointScopes.filter { it.threadId == id }.map { CheckpointScope(it.id, it.cwd, it.label, it.repositoryPath) })
}

internal fun TurnDiffReply.turn(id: ThreadId, ordinal: Long): TurnDiff {
  require(threadId == id && toTurnCount == ordinal && fromTurnCount == ordinal - 1)
  return TurnDiff(id, fromTurnCount, toTurnCount, diff, repositories.map { RepositoryDiff(it.name, it.repositoryPath, it.relativePath, it.diff) })
}

internal fun DiffReply.preview(root: String, kind: DiffKind): DiffPreview {
  require(cwd == root)
  val matching = sources.filter { it.kind == kind.wire }.map { source ->
    val files = source.files.map { DiffFile(it.path, it.previousPath, it.changeType, it.additions.toLong().index(), it.deletions.toLong().index(), it.fingerprint) }
    DiffSource(source.id, kind, source.title, source.baseRef, source.headRef, source.mergeBase, source.diff, source.diffHash, source.truncated, source.patchesDeferred == true, files)
  }
  require(matching.isNotEmpty() || sources.isEmpty())
  return DiffPreview(cwd, generatedAt, incomplete == true, matching)
}

internal fun ThreadSearchReply.search(): ThreadSearch {
  require(matches.size <= 50)
  val found = matches.map {
    val score = it.quality?.toDouble()?.also { value -> require(value.isFinite()) }
    SearchMatch(it.threadId, it.projectId, it.source, it.snippet, it.messageCreatedAt, score, it.hits, it.messageId)
  }
  return ThreadSearch(found, snapshotSequence?.let(::Seq), threads?.let { ShellStreamCodec().searchRows(it) }.orEmpty())
}
