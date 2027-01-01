package dev.deepu.fast.core.issues

import dev.deepu.fast.core.EnvironmentId
import dev.deepu.fast.core.ProjectId
import dev.deepu.fast.core.domain.Timestamp
import dev.deepu.fast.core.pulls.*
import dev.deepu.fast.core.wire.JsonReader
import dev.deepu.fast.core.wire.JsonWriter
import dev.deepu.fast.core.wire.JsonWriter.quote

private inline fun <T> decode(text: String, read: JsonReader.() -> T): T {
  val reader = JsonReader(text)
  if (text.length > MAX_REPLY) reader.fail("oversized issue reply")
  return reader.read().also { reader.expectEnd() }
}

private fun JsonReader.record() = buildMap {
  fields { key ->
    if (key.isBlank() || size >= 1000) fail("invalid issue record")
    put(key, id())
  }
}

private fun JsonReader.flags() = buildSet {
  fields {
    when (peek()) {
      't'.code, 'f'.code -> if (readBoolean()) add(it)
      else -> skipValue()
    }
  }
}

private fun JsonReader.person(candidate: Boolean = false): Assignee {
  var login: String? = null
  var name: String? = null
  var avatar: String? = null
  var bot = false
  var identifier: String? = null
  fields {
    when (it) {
      "login" -> login = id()
      "name" -> name = readStringOrNull()
      "avatarUrl" -> avatar = readStringOrNull()
      "isBot" -> if (!readNull()) bot = readBoolean()
      "id" -> identifier = id()
      else -> skipValue()
    }
  }
  val actor = PullRequestActor(login ?: fail("missing login"), name, avatar, bot)
  return Assignee(identifier ?: if (candidate) fail("missing assignee id") else actor.login, actor)
}

private fun JsonReader.actor() = if (readNull()) null else person().actor

private fun JsonReader.label(): PullRequestLabel {
  var name: String? = null
  var color: String? = null
  fields {
    when (it) {
      "name" -> name = id()
      "color" -> color = readStringOrNull()
      else -> skipValue()
    }
  }
  return PullRequestLabel(name ?: fail("missing label"), color)
}

private fun JsonReader.state(): IssueState {
  var category: IssueCategory? = null
  var name: String? = null
  var reason: String? = null
  fields {
    when (it) {
      "category" -> category = when (readString()) {
        "open" -> IssueCategory.Open
        "closed" -> IssueCategory.Closed
        else -> fail("invalid issue category")
      }
      "name" -> name = id()
      "closeReason" -> if (!readNull()) reason = id()
      else -> skipValue()
    }
  }
  return IssueState(category ?: fail("missing category"), name ?: fail("missing state"), reason)
}

private class Summary {
  var project: ProjectId? = null
  var tracker: String? = null
  var host: String? = null
  var scope: String? = null
  var key: String? = null
  var display: String? = null
  var projectTitle: String? = null
  var title: String? = null
  var url: String? = null
  var author: PullRequestActor? = null
  var state: IssueState? = null
  var created = Timestamp.None
  var updated = Timestamp.None
  var closed = Timestamp.None
  var labels: List<PullRequestLabel>? = null
  var assignees: List<Assignee>? = null
  var count: Int? = null

  fun read(r: JsonReader, field: String) = with(r) {
    when (field) {
      "projectId" -> project = ProjectId(id())
      "projectTitle" -> projectTitle = id()
      "tracker" -> tracker = id()
      "host" -> if (!readNull()) host = id()
      "scope" -> scope = id()
      "key" -> key = id()
      "displayKey" -> display = id()
      "title" -> title = id()
      "url" -> url = id()
      "author" -> author = actor()
      "state" -> state = state()
      "createdAt" -> created = readTimestamp()
      "updatedAt" -> updated = readTimestamp()
      "closedAt" -> closed = readTimestamp()
      "labels" -> labels = items(512) { label() }
      "assignees" -> assignees = items(256) { person() }
      "commentCount" -> count = readIndex()
      else -> skipValue()
    }
  }

  fun entry(r: JsonReader, env: EnvironmentId) = with(r) {
    val binding = IssueScope(tracker ?: fail("missing tracker"), host ?: fail("missing host"), scope ?: fail("missing scope"))
    val link = url ?: fail("missing url")
    val instance = when (binding.tracker) {
      "linear" -> link.substringAfter("://").substringBefore("/issue/").lowercase()
      "jira" -> link.substringAfter("://").substringBefore("/browse/").lowercase()
      else -> null
    }
    IssueEntry(
      IssueRef(env, project ?: fail("missing project"), binding, key ?: fail("missing key"), instance),
      projectTitle ?: fail("missing project title"), display ?: fail("missing display key"),
      title ?: fail("missing title"), link, author, state ?: fail("missing state"),
      created, updated, closed, assignees ?: fail("missing assignees"), labels ?: fail("missing labels"),
      count ?: fail("missing comment count"),
    )
  }
}

private fun JsonReader.summary() = Summary().also { row -> fields { row.read(this, it) } }

private fun JsonReader.tracker(): IssueTracker {
  var tracker: String? = null
  var host: String? = null
  var configured = false
  var detail: String? = null
  fields {
    when (it) {
      "tracker" -> tracker = id()
      "host" -> host = id()
      "configured" -> configured = readBoolean()
      "detail" -> detail = readStringOrNull()
      else -> skipValue()
    }
  }
  return IssueTracker(tracker ?: fail("missing tracker"), host ?: fail("missing host"), configured, detail)
}

private fun JsonReader.projectError(): IssueError {
  var project: ProjectId? = null
  var title: String? = null
  var message: String? = null
  fields {
    when (it) {
      "projectId" -> project = ProjectId(id())
      "projectTitle" -> title = id()
      "message" -> message = readString()
      else -> skipValue()
    }
  }
  return IssueError(project ?: fail("missing project"), title ?: fail("missing title"), message ?: fail("missing message"))
}

private fun JsonReader.comment(): IssueComment {
  var id: String? = null
  var author: PullRequestActor? = null
  var body: String? = null
  var url: String? = null
  var created = Timestamp.None
  var internal = false
  fields {
    when (it) {
      "id" -> id = id()
      "author" -> author = actor()
      "createdAt" -> created = readTimestamp()
      "body" -> body = readString()
      "url" -> url = readStringOrNull()
      "internal" -> if (!readNull()) internal = readBoolean()
      else -> skipValue()
    }
  }
  return IssueComment(id ?: fail("missing comment"), created, author, body ?: fail("missing body"), url, internal)
}

private fun JsonReader.reference(linked: Boolean = false): IssuePull {
  var repo: String? = null
  var number: Int? = null
  var url: String? = null
  var pull = linked
  var title = ""
  var state = ""
  var draft = false
  var closes = false
  fields {
    when (it) {
      "repository" -> repo = id()
      "number" -> number = readIndex().takeIf { n -> n > 0 }
      "url" -> url = id()
      "kind" -> pull = id() == "pull-request"
      "title" -> title = id()
      "state" -> state = id()
      "isDraft" -> draft = readBoolean()
      "closesIssue" -> closes = readBoolean()
      else -> skipValue()
    }
  }
  val ref = IssueReference(repo ?: fail("missing repository"), number ?: fail("invalid number"), url ?: fail("missing url"), pull)
  return IssuePull(ref, title, state, draft, closes)
}

private fun JsonReader.event(): IssueEvent {
  var id: String? = null
  var actor: PullRequestActor? = null
  var kind: String? = null
  var detail: String? = null
  var created = Timestamp.None
  var reference: IssueReference? = null
  fields {
    when (it) {
      "id" -> id = id()
      "actor" -> actor = actor()
      "kind" -> kind = id()
      "detail" -> detail = readStringOrNull()
      "createdAt" -> created = readTimestamp()
      "reference" -> if (!readNull()) reference = reference().reference
      else -> skipValue()
    }
  }
  return IssueEvent(id ?: fail("missing event"), created, actor, kind ?: fail("missing kind"), detail, reference)
}

object IssueCodec {
  fun list(env: EnvironmentId, text: String) = decode(text) {
    var entries: List<IssueEntry>? = null
    var viewers: Map<String, String>? = null
    var cursors: Map<String, String>? = null
    var trackers: List<IssueTracker>? = null
    var errors: List<IssueError>? = null
    var scopes = emptyList<Summary>()
    fields {
      when (it) {
        "entries" -> entries = items(8192) { summary().entry(this, env) }
        "viewers" -> viewers = record()
        "nextCursors" -> cursors = record()
        "trackers" -> trackers = items(1000) { tracker() }
        "errors" -> errors = items(1000) { projectError() }
        "scopes" -> if (!readNull()) scopes = items(4096) { summary() }
        else -> skipValue()
      }
    }
    val rows = entries ?: fail("missing entries")
    val accounts = trackers ?: fail("missing trackers")
    val projects = scopes.groupBy { it.project ?: fail("missing project") }.mapValues { (_, refs) ->
      refs.mapNotNull { row ->
        val tracker = row.tracker ?: fail("missing tracker")
        val host = row.host ?: accounts.singleOrNull { it.tracker == tracker }?.host ?: return@mapNotNull null
        IssueScope(tracker, host, row.scope ?: fail("missing scope"))
      }.toSet()
    }
    IssuePage(rows.take(ROW_LIMIT), cursors ?: fail("missing nextCursors"), viewers ?: fail("missing viewers"),
      accounts, errors ?: fail("missing errors"), projects, rows.size > ROW_LIMIT)
  }

  fun detail(ref: IssueRef, text: String) = decode(text) {
    val row = Summary()
    var body: String? = null
    var writable = false
    var capabilities = emptySet<String>()
    var permissions = emptySet<String>()
    var states = emptyList<IssueState>()
    var viewer: String? = null
    var audiences = false
    var comments: List<IssueComment>? = null
    var cursor: String? = null
    var unavailable = false
    var events = emptyList<IssueEvent>()
    var pulls = emptyList<IssuePull>()
    fields {
      when (it) {
        "body" -> body = readString()
        "writable" -> writable = readBoolean()
        "capabilities" -> capabilities = flags()
        "viewerPermissions" -> permissions = flags()
        "states" -> states = items(512) { state() }
        "viewer" -> viewer = readStringOrNull()
        "commentAudiences" -> if (!readNull()) audiences = readBoolean()
        "comments" -> comments = items(COMMENT_LIMIT) { comment() }.distinctBy { c -> c.id }
        "commentsCursor" -> cursor = if (readNull()) null else id()
        "commentsUnavailable" -> if (!readNull()) unavailable = readBoolean()
        "events" -> events = items(2048) { event() }.distinctBy { e -> e.id }
        "linkedPullRequests" -> pulls = items(512) { reference(true) }.distinctBy { pull -> pull.reference.url }
        else -> row.read(this, it)
      }
    }
    val entry = row.entry(this, ref.environment)
    if (entry.ref.identity != ref.identity || entry.ref.projectId != ref.projectId) fail("wrong issue")
    IssueDetail(entry, body ?: fail("missing body"), writable, capabilities, permissions, states, viewer, audiences,
      comments ?: fail("missing comments"), cursor, unavailable, events, pulls)
  }

  fun comments(text: String) = decode(text) {
    var comments: List<IssueComment>? = null
    var cursor: String? = null
    fields {
      when (it) {
        "comments" -> comments = items(COMMENT_LIMIT) { comment() }
        "nextCursor" -> cursor = if (readNull()) null else id()
        else -> skipValue()
      }
    }
    IssueComments(comments ?: fail("missing comments"), cursor)
  }

  fun candidates(text: String) = decode(text) {
    var labels: List<PullRequestLabel>? = null
    var people: List<Assignee>? = null
    var search = false
    var truncated = false
    fields {
      when (it) {
        "labels" -> labels = items(4096) { label() }
        "assignees" -> people = items(4096) { person(true) }
        "assigneeSearch" -> if (!readNull()) search = readBoolean()
        "truncated" -> truncated = readBoolean()
        else -> skipValue()
      }
    }
    IssueCandidates(labels ?: fail("missing labels"), people ?: fail("missing people"), search, truncated)
  }
}

internal fun listPayload(involvement: Involvement, cursors: Map<String, String>?, refresh: Boolean) =
  listPayload(IssueFilter(involvement = involvement), cursors, refresh)

internal fun listPayload(filter: IssueFilter, cursors: Map<String, String>?, refresh: Boolean) = buildString {
  append("""{"state":"all","limit":30,"involvement":"${filter.involvement.name.lowercase()}"""")
  if (filter.labels.isNotEmpty()) append(""","labels":${filter.labels.sorted().array(20)}""")
  filter.assignee?.let { append(""","assignee":${quote(it)}""") }
  if (filter.sort == IssueSort.Created) append(""","sort":"created"""")
  if (cursors != null) append(""","cursors":${JsonWriter.encodeStringMap(cursors)}""")
  if (refresh) append(""","refresh":true""")
  append('}')
}

internal fun IssueRef.payload(extra: String = "", thread: Boolean = false, candidates: Boolean = false) = buildString {
  append("""{"tracker":${quote(scope.tracker)},"host":${quote(scope.host)},"scope":${quote(scope.scope)}""")
  if (!thread) append(""","projectId":${quote(projectId.value)}""")
  if (!candidates) append(""","key":${quote(key)}""")
  if (extra.isNotEmpty()) append(',').append(extra)
  append('}')
}

private fun List<String>.array(limit: Int): String {
  require(size <= limit && none { it.isBlank() })
  return joinToString(",", "[", "]") { quote(it) }
}

internal fun IssueChange.request(ref: IssueRef, detail: IssueDetail): Pair<String, String> {
  fun update(fields: String) = "issues.update" to ref.payload(fields)
  return when (this) {
    is IssueChange.Move -> {
      require(detail.allows("setState") && state in detail.states && state != detail.entry.state)
      "issues.setState" to ref.payload(""""state":${quote(state.name)}""")
    }
    is IssueChange.Edit -> {
      require(detail.allows("edit"))
      require(title == null || title.isNotBlank() && title.length <= ISSUE_TITLE_LIMIT)
      require(body == null || body.length <= ISSUE_BODY_LIMIT)
      val fields = listOfNotNull(
        if (title != null && title.trim() != detail.entry.title) """"title":${quote(title.trim())}""" else null,
        if (body != null && body != detail.body) """"body":${quote(body)}""" else null,
      )
      require(fields.isNotEmpty())
      update(fields.joinToString(","))
    }
    is IssueChange.Labels -> {
      require(detail.allows("labels"))
      update(""""labels":${labels.map { it.name }.array(50)}""")
    }
    is IssueChange.Assign -> {
      require(detail.allows("assignees"))
      update(""""assignees":${people.map { it.id }.array(if (ref.singleAssignee) 1 else 25)}""")
    }
    is IssueChange.Comment -> {
      require(detail.allows("comment") && body.isNotBlank() && body.length <= ISSUE_BODY_LIMIT && (!publicReply || detail.commentAudiences))
      val audience = if (detail.commentAudiences) ""","audience":"${if (publicReply) "public" else "internal"}"""" else ""
      "issues.comment" to ref.payload(""""body":${quote(body)}$audience""")
    }
  }
}

val IssueRef.singleAssignee get() = scope.tracker in setOf("linear", "jira", "azure-devops")
