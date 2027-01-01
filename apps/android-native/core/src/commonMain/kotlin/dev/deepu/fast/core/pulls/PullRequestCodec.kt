package dev.deepu.fast.core.pulls

import dev.deepu.fast.core.EnvironmentId
import dev.deepu.fast.core.ProjectId
import dev.deepu.fast.core.ThreadId
import dev.deepu.fast.core.ThreadRef
import dev.deepu.fast.core.changes.Side
import dev.deepu.fast.core.domain.Timestamp
import dev.deepu.fast.core.wire.JsonReader

internal const val MAX_REPLY = 4_194_304
internal const val MAX_ROWS = 500
internal const val PAGE_SIZE = 30

internal inline fun <T> decodePulls(text: String, read: JsonReader.() -> T): T {
  val reader = JsonReader(text)
  if (text.length > MAX_REPLY) reader.fail("pull request response too large")
  return reader.read().also { reader.expectEnd() }
}

internal inline fun JsonReader.fields(member: (String) -> Unit) {
  beginObject()
  while (true) member(nextKeyString() ?: break)
}

internal inline fun <T> JsonReader.items(limit: Int, item: JsonReader.() -> T): List<T> {
  beginArray()
  val result = mutableListOf<T>()
  while (nextElement()) {
    if (result.size == limit) fail("too many items")
    result.add(item())
  }
  return result
}

internal fun JsonReader.id(): String = readString().also {
  if (it.isBlank() || it.length > 4096) fail("invalid identifier")
}

private fun JsonReader.optionalId() = if (readNull()) null else id()

private fun JsonReader.observation(): Double {
  if (!isNumber()) fail("invalid observation time")
  return readRaw().toDoubleOrNull()?.takeIf { it.isFinite() } ?: fail("invalid observation time")
}

private fun JsonReader.positive() = readIndex().also { if (it == 0) fail("expected a positive integer") }

private fun JsonReader.strings(): Map<String, String> {
  val result = mutableMapOf<String, String>()
  fields {
    if (it.length > 4096 || result.size >= 1000) fail("invalid record")
    result[it] = id()
  }
  return result
}

private fun JsonReader.actor(): PullRequestActor {
  var login: String? = null
  var name: String? = null
  var avatar: String? = null
  var bot = false
  fields {
    when (it) {
      "login" -> login = id()
      "name" -> name = readStringOrNull()
      "avatarUrl" -> avatar = readStringOrNull()
      "isBot" -> if (!readNull()) bot = readBoolean()
      else -> skipValue()
    }
  }
  return PullRequestActor(login ?: fail("missing login"), name, avatar, bot)
}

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

private fun JsonReader.provider(): PullRequestProvider {
  var host: String? = null
  var configured = false
  var detail: String? = null
  var projects = emptySet<ProjectId>()
  fields {
    when (it) {
      "host" -> host = id()
      "configured" -> configured = readBoolean()
      "detail" -> detail = readStringOrNull()
      "projectIds" -> if (!readNull()) projects = items(4096) { ProjectId(id()) }.toSet()
      else -> skipValue()
    }
  }
  return PullRequestProvider(host ?: fail("missing host"), configured, projects, detail)
}

private fun JsonReader.projectError(): PullRequestError {
  var project: ProjectId? = null
  var message: String? = null
  var reason: String? = null
  fields {
    when (it) {
      "projectId" -> project = ProjectId(id())
      "message" -> message = readString()
      "reason" -> reason = readStringOrNull()
      else -> skipValue()
    }
  }
  return PullRequestError(project ?: fail("missing project"), message ?: fail("missing error"), reason)
}

private fun JsonReader.check(): PullRequestCheck {
  var name: String? = null
  var status = CheckStatus.Unknown
  var attempt: String? = null
  var description: String? = null
  var url: String? = null
  var required: Boolean? = null
  var placeholder = false
  var unreported = false
  fields {
    when (it) {
      "name" -> name = id()
      "status" -> status = when (readString()) {
        "success" -> CheckStatus.Success
        "failure" -> CheckStatus.Failure
        "pending" -> CheckStatus.Pending
        "action-required" -> CheckStatus.ActionRequired
        "cancelled" -> CheckStatus.Cancelled
        "skipped" -> CheckStatus.Skipped
        "neutral" -> CheckStatus.Neutral
        else -> CheckStatus.Unknown
      }
      "attemptId" -> attempt = optionalId()
      "description" -> description = readStringOrNull()
      "url" -> url = readStringOrNull()
      "required" -> if (!readNull()) required = readBoolean()
      "placeholder" -> if (!readNull()) placeholder = readBoolean()
      "unreported" -> if (!readNull()) unreported = readBoolean()
      else -> skipValue()
    }
  }
  return PullRequestCheck(name ?: fail("missing check"), status, attempt, description, url, required, placeholder, unreported)
}

private fun JsonReader.state() = when (readString()) {
  "open" -> PullRequestState.Open
  "merged" -> PullRequestState.Merged
  "closed" -> PullRequestState.Closed
  else -> fail("invalid state")
}

private fun JsonReader.decision() = when (readStringOrNull()) {
  "approved" -> ReviewDecision.Approved
  "changes-requested" -> ReviewDecision.ChangesRequested
  "review-required" -> ReviewDecision.ReviewRequired
  else -> null
}

private fun JsonReader.rollup() = when (readStringOrNull()) {
  "passing" -> ChecksState.Passing
  "failing" -> ChecksState.Failing
  "pending" -> ChecksState.Pending
  else -> null
}

private class Summary {
  var title: String? = null
  var state: PullRequestState? = null
  var draft = false
  var head: String? = null
  var base: String? = null
  var updated = Timestamp.None
  var decision: ReviewDecision? = null
  var rollup: ChecksState? = null

  fun read(r: JsonReader, field: String) {
    when (field) {
      "title" -> title = r.readString()
      "state" -> state = r.state()
      "isDraft" -> if (!r.readNull()) draft = r.readBoolean()
      "headBranch" -> head = r.id()
      "baseBranch" -> base = r.id()
      "updatedAt" -> updated = r.readTimestamp()
      "reviewDecision" -> decision = r.decision()
      "checksState" -> rollup = r.rollup()
      else -> r.skipValue()
    }
  }

  fun status(r: JsonReader) = if (draft && state == PullRequestState.Open) PullRequestState.Draft else state ?: r.fail("missing state")
}

private class Details {
  var body: String? = null
  var headSha: String? = null
  var changedFiles = 0
  var checks: List<PullRequestCheck>? = null
  var observedAt: Double? = null
  var approvals: Int? = null
  var blocks: Boolean? = null
  var reviewers = emptyList<PullRequestActor>()
  var workspaceRoot: String? = null
  var headRepository: String? = null
  val controls = ControlReader()
  var diff = false
  var capabilities = ReviewAccess()
  var viewer = ReviewAccess()
}

private fun JsonReader.entry(env: EnvironmentId, target: PullRequestRef? = null, details: Details? = null): PullRequestEntry {
  val summary = Summary()
  var host = target?.key?.host
  var repository: String? = null
  var number: Int? = null
  var project: ProjectId? = null
  var projectTitle: String? = null
  var provider: String? = null
  var url: String? = null
  var viewer: String? = null
  var author: PullRequestActor? = null
  var requested = false
  var created = Timestamp.None
  var additions: Int? = null
  var deletions: Int? = null
  var mergeability: String? = null
  var rebase: Boolean? = null
  var labels = emptyList<PullRequestLabel>()
  var visibility: String? = null
  fields { field ->
    when (field) {
      "host" -> host = id()
      "repository" -> repository = id()
      "number" -> number = positive()
      "projectId" -> project = ProjectId(id())
      "projectTitle" -> projectTitle = readString()
      "provider" -> provider = id()
      "url" -> url = id()
      "viewer" -> if (!readNull()) viewer = id()
      "author" -> author = if (readNull()) null else actor()
      "viewerReviewRequested" -> requested = readBoolean()
      "createdAt" -> created = readTimestamp()
      "additions" -> additions = readIndex()
      "deletions" -> deletions = readIndex()
      "mergeability" -> mergeability = readString()
      "rebaseRequired" -> if (!readNull()) rebase = readBoolean()
      "labels" -> labels = items(256) { label() }
      "visibility" -> if (!readNull()) visibility = readString()
      "observedAt" -> if (details == null) skipValue() else if (!readNull()) details.observedAt = observation()
      "body" -> if (details != null) details.body = readString() else skipValue()
      "headSha" -> if (details != null) details.headSha = optionalId() else skipValue()
      "changedFiles" -> if (details != null) details.changedFiles = readIndex() else skipValue()
      "checks" -> if (details != null) details.checks = items(2048) { check() } else skipValue()
      "workflowApprovalsRequired" -> if (details == null) skipValue() else if (!readNull()) details.approvals = readIndex()
      "unresolvedThreadsBlockMerge" -> if (details == null) skipValue() else if (!readNull()) details.blocks = readBoolean()
      "reviewers" -> if (details != null) details.reviewers = items(512) { actor() } else skipValue()
      "workspaceRoot" -> if (details != null) details.workspaceRoot = id() else skipValue()
      "headRepositoryNameWithOwner" -> if (details != null) details.headRepository = optionalId() else skipValue()
      "autoMergeEnabled" -> if (details == null) skipValue() else if (!readNull()) details.controls.autoMerge = readBoolean()
      "mergeCapabilities" -> if (details == null) skipValue() else if (!readNull()) details.controls.mergeCapabilities(this)
      "viewerPermissions" -> if (details != null) details.viewer = reviewAccess(details.controls) else skipValue()
      "capabilities" -> if (details != null) {
        var comment = false
        fields {
          when (it) {
            "diff" -> details.diff = readBoolean()
            "comment" -> comment = readBoolean()
            "review" -> details.capabilities = reviewAccess()
            else -> details.controls.read(this, it, false)
          }
        }
        details.capabilities = details.capabilities.copy(comment = comment)
      } else skipValue()
      else -> summary.read(this, field)
    }
  }
  val key = PullRequestKey(host ?: fail("missing host"), repository ?: fail("missing repo"), number ?: fail("missing number"))
  val ref = PullRequestRef(env, project ?: fail("missing project"), key)
  if (target != null && (key.canonical != target.key.canonical || ref.projectId != target.projectId)) fail("wrong pull request")
  return PullRequestEntry(
    ref, summary.title ?: fail("missing title"), summary.status(this), summary.updated, url ?: fail("missing url"),
    summary.head ?: fail("missing head"), summary.base ?: fail("missing base"), author, viewer, requested, provider, projectTitle,
    created, additions ?: 0, deletions ?: 0, summary.decision, summary.rollup, mergeability, rebase, labels, visibility,
    statsLoaded = additions != null && deletions != null && (details != null || additions != 0 || deletions != 0),
  )
}

private fun JsonReader.comment(thread: Boolean): PullRequestComment {
  var identifier: String? = null
  var kind = if (thread) "review-comment" else "issue-comment"
  var author: PullRequestActor? = null
  var body: String? = null
  var created = Timestamp.None
  var edited = Timestamp.None
  var url: String? = null
  var path: String? = null
  var reviewUrl: String? = null
  var reviewState: String? = null
  var confirmed: Boolean? = null
  fields {
    when (it) {
      "id" -> identifier = id()
      "kind" -> kind = readString()
      "author" -> author = if (readNull()) null else actor()
      "body" -> body = readString()
      "createdAt" -> created = readTimestamp()
      "editedAt" -> edited = readTimestamp()
      "url" -> url = readStringOrNull()
      "path" -> path = readStringOrNull()
      "reviewUrl" -> reviewUrl = readStringOrNull()
      "reviewState" -> reviewState = readStringOrNull()?.trim()?.uppercase()?.replace('-', '_')
      "approvalConfirmed" -> if (!readNull()) confirmed = readBoolean()
      else -> skipValue()
    }
  }
  return PullRequestComment(identifier ?: fail("missing comment"), kind, author, body ?: fail("missing body"), created, edited, url, path, reviewUrl, reviewState, confirmed)
}

private fun JsonReader.conversation(): PullRequestReviewThread {
  var identifier: String? = null
  var path: String? = null
  var line: Int? = null
  var side = Side.New
  var resolved = false
  var canResolve = true
  var outdated = false
  var comments = emptyList<PullRequestComment>()
  var count: Int? = null
  var next: String? = null
  fields {
    when (it) {
      "id" -> identifier = id()
      "path" -> path = readStringOrNull()
      "line" -> line = if (readNull()) null else positive()
      "side" -> side = when (readString()) {
        "left" -> Side.Old
        "right" -> Side.New
        else -> fail("unknown diff side")
      }
      "isResolved" -> resolved = readBoolean()
      "canResolve" -> if (!readNull()) canResolve = readBoolean()
      "isOutdated" -> outdated = readBoolean()
      "comments" -> comments = items(2048) { comment(true) }
      "commentCount" -> if (!readNull()) count = readIndex()
      "nextCommentsCursor" -> next = optionalId()
      else -> skipValue()
    }
  }
  return PullRequestReviewThread(identifier ?: fail("missing thread"), path, line, side, resolved, outdated, comments, count ?: comments.size, next, canResolve)
}

private fun JsonReader.linked(env: EnvironmentId): LinkedThread {
  var thread: ThreadId? = null
  var project: ProjectId? = null
  var title = ""
  var archived = Timestamp.None
  var settled = false
  fields {
    when (it) {
      "id" -> thread = ThreadId(id())
      "projectId" -> project = ProjectId(id())
      "title" -> title = readString()
      "archivedAt" -> archived = readTimestamp()
      "settled" -> if (!readNull()) settled = readBoolean()
      else -> skipValue()
    }
  }
  return LinkedThread(ThreadRef(env, thread ?: fail("missing thread")), project ?: fail("missing project"), title, archived, settled)
}

private fun JsonReader.snapshot(): PullRequestSnapshot {
  val summary = Summary()
  var synced = Timestamp.None
  fields {
    if (it == "syncedAt") synced = readTimestamp() else summary.read(this, it)
  }
  return PullRequestSnapshot(
    summary.title ?: fail("missing title"), summary.status(this), summary.head ?: fail("missing head"),
    summary.base ?: fail("missing base"), summary.updated, synced, summary.decision, summary.rollup,
  )
}

object PullRequestCodec {
  fun list(environment: EnvironmentId, text: String) = decodePulls(text) {
    var entries: List<PullRequestEntry>? = null
    var providers: List<PullRequestProvider>? = null
    var errors: List<PullRequestError>? = null
    var truncated: Boolean? = null
    var viewers: Map<String, String>? = null
    var cursors: Map<String, String>? = null
    var clipped = false
    fields {
      when (it) {
        "entries" -> {
          beginArray()
          val rows = mutableListOf<PullRequestEntry>()
          fun trim() {
            val newest = rows.newestEntries()
            if (newest.size > MAX_ROWS) clipped = true
            rows.clear()
            rows.addAll(newest.take(MAX_ROWS))
          }
          while (nextElement()) {
            rows.add(entry(environment))
            if (rows.size == MAX_ROWS * 2) trim()
          }
          trim()
          entries = rows
        }
        "viewers" -> viewers = strings().mapKeys { (host, _) -> host.lowercase() }
        "providers" -> providers = items(1000) { provider() }
        "errors" -> errors = items(1000) { projectError() }
        "truncated" -> truncated = readBoolean()
        "nextCursors" -> cursors = strings()
        else -> skipValue()
      }
    }
    PullRequestList(
      entries ?: fail("missing entries"),
      viewers ?: fail("missing viewers"),
      providers ?: fail("missing providers"),
      errors ?: fail("missing errors"),
      (truncated ?: fail("missing truncated")) || clipped,
      cursors ?: fail("missing cursors"),
    )
  }

  fun detail(ref: PullRequestRef, text: String) = decodePulls(text) {
    val details = Details()
    val entry = entry(ref.environment, ref, details)
    val checks = PullRequestChecks(entry.state, details.checks ?: fail("missing checks"), details.approvals, details.observedAt)
    PullRequestDetail(
      entry.copy(checksState = checks.summary.state), details.body ?: fail("missing body"), details.headSha,
      details.changedFiles, checks, details.blocks, details.reviewers, details.diff,
      details.capabilities.allowedBy(details.viewer).let { if (entry.open) it else it.copy(verdicts = emptySet(), inline = false) },
      details.controls.build(entry, details.approvals), details.workspaceRoot, details.headRepository,
    )
  }

  fun checks(text: String): PullRequestChecks? = decodePulls(text) {
    if (readNull()) return@decodePulls null
    var status: PullRequestState? = null
    var checks: List<PullRequestCheck>? = null
    var approvals: Int? = null
    var observedAt: Double? = null
    fields {
      when (it) {
        "observedAt" -> if (!readNull()) observedAt = observation()
        "state" -> status = state()
        "checks" -> checks = items(2048) { check() }
        "workflowApprovalsRequired" -> if (!readNull()) approvals = readIndex()
        else -> skipValue()
      }
    }
    PullRequestChecks(status ?: fail("missing state"), checks ?: fail("missing checks"), approvals, observedAt)
  }

  fun activity(text: String) = decodePulls(text) {
    var comments: List<PullRequestComment>? = null
    var count: Int? = null
    var truncated: Boolean? = null
    var review: List<PullRequestReviewThread>? = null
    var overview = emptyList<PullRequestReviewThread>()
    var reviewsTruncated = false
    var approvers: List<PullRequestActor>? = null
    var newest: Timestamp? = null
    fields {
      when (it) {
        "comments" -> comments = items(4096) { comment(false) }
        "commentCount" -> count = readIndex()
        "commentsTruncated" -> truncated = readBoolean()
        "reviewThreads" -> review = items(2048) { conversation() }
        "overviewThreads" -> if (!readNull()) overview = items(2048) { conversation() }
        "reviewThreadsTruncated" -> if (!readNull()) reviewsTruncated = readBoolean()
        "currentApprovers" -> approvers = items(512) { actor() }
        "commits" -> {
          var latest = Timestamp.None
          beginArray()
          while (nextElement()) fields { key ->
            if (key == "committedDate") latest = maxOf(latest, readTimestamp()) else skipValue()
          }
          newest = latest
        }
        else -> skipValue()
      }
    }
    PullRequestActivity(
      comments ?: fail("missing comments"),
      count ?: fail("missing comment count"),
      truncated ?: fail("missing comments truncation"),
      review ?: fail("missing review threads"),
      overview, reviewsTruncated, approvers, newest ?: fail("missing commits"),
    )
  }

  fun linkedThreads(environment: EnvironmentId, text: String) = decodePulls(text) {
    var threads: List<LinkedThread>? = null
    fields {
      if (it == "threads") threads = items(2048) { linked(environment) } else skipValue()
    }
    threads ?: fail("missing threads")
  }

  internal fun replies(text: String) = decodePulls(text) {
    var comments: List<PullRequestComment>? = null
    var next: String? = null
    fields {
      when (it) {
        "comments" -> comments = items(MAX_ROWS) { comment(true) }
        "nextCursor" -> next = optionalId()
        else -> skipValue()
      }
    }
    (comments ?: fail("missing comments")) to next
  }

  fun threadLinks(thread: ThreadRef, text: String) = decodePulls(text) {
    items(512) {
      var host: String? = null
      var repository: String? = null
      var number: Int? = null
      var url: String? = null
      var source: String? = null
      var target = false
      var linked = Timestamp.None
      var snapshot: PullRequestSnapshot? = null
      fields {
        when (it) {
          "host" -> host = id()
          "repository" -> repository = id()
          "number" -> number = positive()
          "url" -> url = id()
          "source" -> source = id()
          "reviewTarget" -> target = readBoolean()
          "linkedAt" -> linked = readTimestamp()
          "snapshot" -> snapshot = if (readNull()) null else snapshot()
          else -> skipValue()
        }
      }
      val key = PullRequestKey(host ?: fail("missing host"), repository ?: fail("missing repo"), number ?: fail("missing number"))
      ThreadPullRequestLink(thread, key, source ?: fail("missing source"), url ?: fail("missing url"), linked, target, snapshot)
    }
  }
}

internal data class PullStat(val additions: Int, val deletions: Int)

internal fun PullRequestCodec.stats(text: String, refs: List<PullRequestRef>): Map<PullRequestRef, PullStat> = decodePulls(text) {
  val result = mutableMapOf<PullRequestRef, PullStat>()
  fields { field ->
    if (field != "stats") skipValue() else items(MAX_ROWS) {
      var project: ProjectId? = null
      var host: String? = null
      var repository: String? = null
      var number: Int? = null
      var additions: Int? = null
      var deletions: Int? = null
      fields {
        when (it) {
          "projectId" -> project = ProjectId(id())
          "host" -> host = optionalId()
          "repository" -> repository = id()
          "number" -> number = positive()
          "additions" -> additions = readIndex()
          "deletions" -> deletions = readIndex()
          else -> skipValue()
        }
      }
      val match = refs.singleOrNull { ref ->
        ref.projectId == project && ref.key.number == number && ref.key.repository.equals(repository, true) &&
          (host == null || ref.key.host.equals(host, true))
      }
      if (match != null) result[match] = PullStat(additions ?: fail("missing additions"), deletions ?: fail("missing deletions"))
    }
  }
  result
}
