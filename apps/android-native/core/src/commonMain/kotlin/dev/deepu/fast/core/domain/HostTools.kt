package dev.deepu.fast.core.domain

import dev.deepu.fast.core.MessageId
import dev.deepu.fast.core.ProjectId
import dev.deepu.fast.core.RunId
import dev.deepu.fast.core.ThreadId
import dev.deepu.fast.core.engine.SessionIdentity
import dev.deepu.fast.core.facts.HostFacts

sealed interface ToolResult<out T> {
  data class Ok<T>(val value: T, val session: SessionIdentity) : ToolResult<T>
  data object Denied : ToolResult<Nothing>
  data object Disconnected : ToolResult<Nothing>
  data object Unsupported : ToolResult<Nothing>
  data object Unconfirmed : ToolResult<Nothing>
  data object Stale : ToolResult<Nothing>
  data object Malformed : ToolResult<Nothing>
  data class Refused(val tag: String, val message: String?) : ToolResult<Nothing>
}

data class DemandConfig(val facts: HostFacts, val usage: Map<String, UsageLimits>)
data class UsageLimits(val checkedAt: String, val needsUsageAccess: Boolean, val unavailable: String?, val message: String?, val windows: List<UsageWindow>)
data class UsageWindow(val id: String, val kind: String, val label: String, val modelIds: List<String>, val providerIds: List<String>, val usedPercent: Double, val resetsAt: String?)
data class RuntimeLimit(val mode: RuntimeMode, val reason: String)

data class HostResources(
  val sampledAt: Long,
  val cpuUtilization: Double?,
  val availableMemoryBytes: Long,
  val totalMemoryBytes: Long,
  val disks: List<HostDisk>,
  val diskFreeBytes: Long?,
  val diskTotalBytes: Long?,
)
data class HostDisk(val mount: String, val freeBytes: Long, val totalBytes: Long, val isT3Storage: Boolean, val isWslDrive: Boolean)

data class ThreadDetails(val activeProviderThreadId: String?, val context: ContextUsage?, val plans: List<TodoList>)
data class ContextUsage(val usedTokens: Long, val maxTokens: Long?)
data class TodoList(val runId: RunId?, val reportedByRunId: RunId?, val steps: List<PlanStep>)
data class PlanStep(val id: String, val text: String, val status: String)

data class ThreadCheckpoints(val checkpoints: List<TurnCheckpoint>, val scopes: List<CheckpointScope>)
data class TurnCheckpoint(val id: String, val scopeId: String, val runId: RunId?, val appRunOrdinal: Long?, val status: String, val ref: String, val files: List<CheckpointFile>, val filesTotal: FileTotals?)
data class CheckpointScope(val id: String, val cwd: String, val label: String?, val repositoryPath: String?)
data class TurnDiff(val threadId: ThreadId, val fromTurnCount: Long, val toTurnCount: Long, val diff: String, val repositories: List<RepositoryDiff>)
data class RepositoryDiff(val name: String, val repositoryPath: String, val relativePath: String, val diff: String)

enum class DiffKind(internal val wire: String) { WorkingTree("working-tree"), BranchRange("branch-range") }
data class DiffPreview(val cwd: String, val generatedAt: String, val incomplete: Boolean, val sources: List<DiffSource>)
data class DiffSource(
  val id: String,
  val kind: DiffKind,
  val title: String,
  val baseRef: String?,
  val headRef: String?,
  val mergeBase: String?,
  val diff: String,
  val diffHash: String,
  val truncated: Boolean,
  val patchesDeferred: Boolean,
  val files: List<DiffFile>,
)
data class DiffFile(val path: String, val previousPath: String?, val changeType: String?, val additions: Int, val deletions: Int, val fingerprint: String?)

data class ThreadSearch(val matches: List<SearchMatch>, val snapshotSequence: Seq?, val threads: List<ThreadSummary>)
data class SearchMatch(
  val threadId: ThreadId,
  val projectId: ProjectId,
  val source: String,
  val snippet: String,
  val messageCreatedAt: String?,
  val quality: Double?,
  val hits: Long?,
  val messageId: MessageId?,
)
