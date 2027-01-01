package dev.deepu.fast.core.issues

import dev.deepu.fast.core.EnvironmentId
import dev.deepu.fast.core.ProjectId
import dev.deepu.fast.core.domain.Timestamp
import dev.deepu.fast.core.pulls.PullRequestActor
import dev.deepu.fast.core.pulls.PullRequestLabel

internal const val ROW_LIMIT = 500
internal const val COMMENT_LIMIT = 500
const val ISSUE_BODY_LIMIT = 65_536
const val ISSUE_TITLE_LIMIT = 1024

enum class IssueCategory { Open, Closed }
enum class IssueSort { Updated, Created, Comments }
enum class Involvement { All, Assigned, Authored, Mentioned }

data class IssueState(val category: IssueCategory, val name: String, val closeReason: String? = null)

data class IssueScope(val tracker: String, val host: String, val scope: String) {
  val canonical get() = copy(host = host.trim().lowercase(), scope = scope.trim().lowercase())
}

data class IssueRef(
  val environment: EnvironmentId,
  val projectId: ProjectId,
  val scope: IssueScope,
  val key: String,
  val instance: String? = null,
) {
  val identity = Triple(scope.canonical, instance, key.trim().lowercase())
}

data class IssueEntry(
  val ref: IssueRef,
  val projectTitle: String,
  val displayKey: String,
  val title: String,
  val url: String,
  val author: PullRequestActor?,
  val state: IssueState,
  val createdAt: Timestamp,
  val updatedAt: Timestamp,
  val closedAt: Timestamp,
  val assignees: List<Assignee>,
  val labels: List<PullRequestLabel>,
  val commentCount: Int,
)

data class IssueError(val projectId: ProjectId, val projectTitle: String, val message: String)
data class IssueTracker(val tracker: String, val host: String, val configured: Boolean, val detail: String?)
data class IssuePage(
  val entries: List<IssueEntry>,
  val nextCursors: Map<String, String>,
  val viewers: Map<String, String>,
  val trackers: List<IssueTracker>,
  val errors: List<IssueError>,
  val scopes: Map<ProjectId, Set<IssueScope>>,
  val truncated: Boolean = false,
  val firstPageErrors: List<IssueError> = errors,
) {
  val hasMore get() = nextCursors.isNotEmpty() && entries.size < ROW_LIMIT
}

data class IssueSource(val environment: EnvironmentId, val page: IssuePage, val online: Boolean = true, val stale: Boolean = false)
data class IssueRow(val entry: IssueEntry, val online: Boolean, val stale: Boolean, val sources: List<IssueRef>)

data class IssueFilter(
  val category: IssueCategory? = IssueCategory.Open,
  val project: IssueScope? = null,
  val search: String = "",
  val computer: EnvironmentId? = null,
  val projectId: ProjectId? = null,
  val labels: Set<String> = emptySet(),
  val assignee: String? = null,
  val involvement: Involvement = Involvement.All,
  val sort: IssueSort = IssueSort.Updated,
) {
  internal fun listing() = copy(
    category = null, project = null, search = "", computer = null, projectId = null,
    sort = if (sort == IssueSort.Comments) IssueSort.Updated else sort,
  )
}

internal fun List<IssueSource>.aggregate(filter: IssueFilter): List<IssueRow> {
  val query = filter.search.trim()
  val candidates = filter { filter.computer == null || it.environment == filter.computer }.flatMap { source ->
    val failed = source.page.errors.mapTo(mutableSetOf()) { it.projectId }
    source.page.entries.mapNotNull { entry ->
      val ref = entry.ref
      if (filter.project != null && ref.scope.canonical != filter.project.canonical ||
        filter.projectId != null && ref.projectId != filter.projectId) return@mapNotNull null
      IssueRow(entry, source.online, source.stale || !source.online || ref.projectId in failed, listOf(ref))
    }
  }
  val preference = compareBy<IssueRow> { it.stale }.thenByDescending { it.online }
    .thenByDescending { it.entry.updatedAt }.thenBy { it.entry.ref.environment.value }
  return candidates.groupBy { it.entry.ref.identity }.values.mapNotNull { copies ->
    val best = copies.minWith(preference)
    val entry = best.entry
    if (filter.category != null && entry.state.category != filter.category) return@mapNotNull null
    if (filter.assignee != null && entry.assignees.none { it.actor.login.equals(filter.assignee, true) }) return@mapNotNull null
    if (!filter.labels.all { name -> entry.labels.any { it.name.equals(name, true) } }) return@mapNotNull null
    if (query.isNotEmpty() && copies.none { it.entry.matches(query) }) return@mapNotNull null
    best.copy(sources = copies.map { it.entry.ref }.distinct())
  }.sortedWith(when (filter.sort) {
    IssueSort.Updated -> compareByDescending { it.entry.updatedAt }
    IssueSort.Created -> compareByDescending { it.entry.createdAt }
    IssueSort.Comments -> compareByDescending<IssueRow> { it.entry.commentCount }.thenByDescending { it.entry.updatedAt }
  })
}

private fun IssueEntry.matches(query: String) =
  listOfNotNull(title, displayKey, ref.key, projectTitle, ref.scope.host, ref.scope.scope, author?.login).any { it.contains(query, true) } ||
    assignees.any { it.actor.login.contains(query, true) } || labels.any { it.name.contains(query, true) }

sealed interface IssueActivity {
  val id: String
  val createdAt: Timestamp
}

data class IssueComment(
  override val id: String,
  override val createdAt: Timestamp,
  val author: PullRequestActor?,
  val body: String,
  val url: String?,
  val internal: Boolean,
) : IssueActivity

data class IssueReference(val repository: String, val number: Int, val url: String, val pullRequest: Boolean)
data class IssueEvent(
  override val id: String,
  override val createdAt: Timestamp,
  val actor: PullRequestActor?,
  val kind: String,
  val detail: String?,
  val reference: IssueReference?,
) : IssueActivity

data class IssuePull(val reference: IssueReference, val title: String, val state: String, val isDraft: Boolean, val closesIssue: Boolean)
data class IssueComments(val comments: List<IssueComment>, val nextCursor: String?)
data class Assignee(val id: String, val actor: PullRequestActor)
data class IssueCandidates(
  val labels: List<PullRequestLabel>,
  val assignees: List<Assignee>,
  val assigneeSearch: Boolean,
  val truncated: Boolean,
)

data class IssueDetail(
  val entry: IssueEntry,
  val body: String,
  val writable: Boolean,
  val capabilities: Set<String>,
  val permissions: Set<String>,
  val states: List<IssueState>,
  val viewer: String?,
  val commentAudiences: Boolean,
  val comments: List<IssueComment>,
  val commentsCursor: String?,
  val commentsUnavailable: Boolean,
  val events: List<IssueEvent>,
  val linkedPullRequests: List<IssuePull>,
) {
  fun allows(action: String) = writable && action in permissions && (action == "setState" || action in capabilities)
  val canLoadComments get() = commentsCursor != null && comments.size < COMMENT_LIMIT
  val timeline get() = (comments + events).sortedBy { it.createdAt }
}

sealed interface IssueChange {
  data class Move(val state: IssueState) : IssueChange
  data class Edit(val title: String? = null, val body: String? = null) : IssueChange
  data class Labels(val labels: List<PullRequestLabel>) : IssueChange
  data class Assign(val people: List<Assignee>) : IssueChange
  data class Comment(val body: String, val publicReply: Boolean = false) : IssueChange
}
