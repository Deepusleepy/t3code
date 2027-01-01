package dev.deepu.fast.core.pulls

import dev.deepu.fast.core.EnvironmentId
import dev.deepu.fast.core.ProjectId
import dev.deepu.fast.core.ThreadRef
import dev.deepu.fast.core.changes.ChangeFile
import dev.deepu.fast.core.changes.Side
import dev.deepu.fast.core.domain.Timestamp

data class PullRequestKey(val host: String, val repository: String, val number: Int) {
  val canonical get() = copy(host = host.lowercase(), repository = repository.lowercase())
  val repositoryKey get() = "${host.lowercase()}/${repository.lowercase()}"
}

data class PullRequestRef(val environment: EnvironmentId, val projectId: ProjectId, val key: PullRequestKey)

enum class PullRequestState { Open, Draft, Closed, Merged }
enum class ReviewDecision { Approved, ChangesRequested, ReviewRequired }
enum class ChecksState { Passing, Failing, Pending }
enum class CheckStatus { Success, Failure, Cancelled, Pending, ActionRequired, Skipped, Neutral, Unknown }

data class PullRequestActor(val login: String, val name: String? = null, val avatarUrl: String? = null, val isBot: Boolean = false)
data class PullRequestLabel(val name: String, val color: String?)

data class PullRequestEntry(
  val ref: PullRequestRef,
  val title: String,
  val state: PullRequestState,
  val updatedAt: Timestamp,
  val url: String,
  val headBranch: String,
  val baseBranch: String,
  val author: PullRequestActor? = null,
  val viewer: String? = null,
  val viewerReviewRequested: Boolean = false,
  val provider: String? = null,
  val projectTitle: String? = null,
  val createdAt: Timestamp = Timestamp.None,
  val additions: Int = 0,
  val deletions: Int = 0,
  val reviewDecision: ReviewDecision? = null,
  val checksState: ChecksState? = null,
  val mergeability: String? = null,
  val rebaseRequired: Boolean? = null,
  val labels: List<PullRequestLabel> = emptyList(),
  val visibility: String? = null,
  val statsLoaded: Boolean = additions != 0 || deletions != 0,
) {
  val key = ref.key.canonical
  val open get() = state == PullRequestState.Open || state == PullRequestState.Draft
}

data class PullRequestProvider(val host: String, val configured: Boolean, val projectIds: Set<ProjectId>, val detail: String? = null)
data class PullRequestError(val projectId: ProjectId, val message: String, val reason: String?) {
  internal val mayRetain get() = reason != "forbidden" && reason != "unauthenticated" && reason != "not-found"
}

data class PullRequestList(
  val entries: List<PullRequestEntry>,
  val viewers: Map<String, String> = emptyMap(),
  val providers: List<PullRequestProvider> = emptyList(),
  val errors: List<PullRequestError> = emptyList(),
  val truncated: Boolean = false,
  val nextCursors: Map<String, String> = emptyMap(),
  val limit: Int = PAGE_SIZE,
  internal val cursorErrors: Set<ProjectId> = emptySet(),
) {
  val hasMore get() = entries.size < MAX_ROWS && (nextCursors.isNotEmpty() || truncated && limit < MAX_ROWS)
}

data class PullRequestCheck(
  val name: String,
  val status: CheckStatus,
  val attemptId: String? = null,
  val description: String? = null,
  val url: String? = null,
  val required: Boolean? = null,
  val placeholder: Boolean = false,
  val unreported: Boolean = false,
)

data class CheckSummary(
  val total: Int,
  val passed: Int,
  val failed: Int,
  val pending: Int,
  val actionRequired: Int,
  val unreported: Int,
  val incomplete: Boolean,
) {
  val state get() = when {
    failed > 0 -> ChecksState.Failing
    pending + actionRequired + unreported > 0 -> ChecksState.Pending
    passed == 0 || incomplete -> null
    else -> ChecksState.Passing
  }
}

data class PullRequestChecks(
  val state: PullRequestState,
  val checks: List<PullRequestCheck>,
  val workflowApprovalsRequired: Int? = null,
  val observedAt: Double? = null,
) {
  val summary: CheckSummary
    get() {
      val runs = checks.filterNot { it.placeholder }
      return CheckSummary(
        total = runs.size,
        passed = runs.count { !it.unreported && it.status == CheckStatus.Success },
        failed = runs.count { !it.unreported && (it.status == CheckStatus.Failure || it.status == CheckStatus.Cancelled) },
        pending = runs.count { !it.unreported && it.status == CheckStatus.Pending },
        actionRequired = maxOf(workflowApprovalsRequired ?: 0, runs.count { !it.unreported && it.status == CheckStatus.ActionRequired }),
        unreported = runs.count { it.unreported },
        incomplete = checks.size != runs.size || runs.any { it.status == CheckStatus.Unknown },
      )
    }
}

data class PullRequestDetail(
  val entry: PullRequestEntry,
  val body: String,
  val headSha: String?,
  val changedFiles: Int,
  val checks: PullRequestChecks,
  val unresolvedThreadsBlockMerge: Boolean?,
  val reviewers: List<PullRequestActor>,
  val supportsDiff: Boolean,
  val access: ReviewAccess = ReviewAccess(),
  val controls: PullControls = PullControls(),
  val workspaceRoot: String? = null,
  val headRepository: String? = null,
  val accountId: String? = null,
  val routingUnsupported: Boolean = false,
) {
  internal fun withChecks(update: PullRequestChecks): PullRequestDetail {
    val previous = checks.observedAt
    if (previous != null && update.observedAt != null && update.observedAt < previous) return this
    val state = if (!entry.open || update.state == PullRequestState.Open) entry.state else update.state
    val approvals = update.workflowApprovalsRequired ?: checks.workflowApprovalsRequired
    val latest = update.copy(state = state, observedAt = update.observedAt ?: previous, workflowApprovalsRequired = approvals)
    return copy(entry = entry.copy(state = state, checksState = latest.summary.state), checks = latest)
  }
}

data class PullRequestComment(
  val id: String,
  val kind: String,
  val author: PullRequestActor?,
  val body: String,
  val createdAt: Timestamp,
  val editedAt: Timestamp,
  val url: String?,
  val path: String?,
  val reviewUrl: String?,
  val reviewState: String?,
  val approvalConfirmed: Boolean?,
)

data class PullRequestReviewThread(
  val id: String,
  val path: String?,
  val line: Int?,
  val side: Side,
  val isResolved: Boolean,
  val isOutdated: Boolean,
  val comments: List<PullRequestComment>,
  val commentCount: Int,
  val nextCommentsCursor: String?,
  val canResolve: Boolean = true,
)

data class PullRequestActivity(
  val comments: List<PullRequestComment>,
  val commentCount: Int,
  val commentsTruncated: Boolean,
  val reviewThreads: List<PullRequestReviewThread>,
  val overviewThreads: List<PullRequestReviewThread>,
  val reviewThreadsTruncated: Boolean,
  val currentApprovers: List<PullRequestActor>?,
  val newestCommit: Timestamp,
) {
  val unresolvedCount get() = reviewThreads.count { !it.isResolved } + overviewThreads.count { !it.isResolved }

  val approvers: List<PullRequestActor>
    get() {
      val latest = mutableMapOf<String, PullRequestComment>()
      for (review in comments) {
        if (review.kind != "review" || review.reviewState !in verdicts) continue
        val login = review.author?.login?.lowercase() ?: continue
        if (review.createdAt >= (latest[login]?.createdAt ?: Timestamp.None)) latest[login] = review
      }
      val approved = mutableMapOf<String, PullRequestActor>()
      for ((login, review) in latest) {
        if (review.reviewState == "APPROVED" && (review.approvalConfirmed ?: (review.createdAt >= newestCommit))) {
          approved[login] = checkNotNull(review.author)
        }
      }
      for (actor in currentApprovers.orEmpty()) approved[actor.login.lowercase()] = actor
      return approved.values.toList()
    }

  private companion object {
    val verdicts = setOf("APPROVED", "CHANGES_REQUESTED", "DISMISSED")
  }
}

data class PullRequestDiff(
  val files: List<ChangeFile>,
  val truncated: Boolean,
  val nextCursor: String?,
  val withheldFilesReadable: Boolean,
  val withheldPaths: Set<String>,
  val headSha: String? = null,
)

data class LinkedThread(val ref: ThreadRef, val projectId: ProjectId, val title: String, val archivedAt: Timestamp, val settled: Boolean)

data class ThreadPullRequestLink(
  val thread: ThreadRef,
  val key: PullRequestKey,
  val source: String,
  val url: String,
  val linkedAt: Timestamp,
  val reviewTarget: Boolean,
  val snapshot: PullRequestSnapshot?,
)

data class PullRequestSnapshot(
  val title: String,
  val state: PullRequestState,
  val headBranch: String,
  val baseBranch: String,
  val updatedAt: Timestamp,
  val syncedAt: Timestamp,
  val reviewDecision: ReviewDecision?,
  val checksState: ChecksState?,
)
