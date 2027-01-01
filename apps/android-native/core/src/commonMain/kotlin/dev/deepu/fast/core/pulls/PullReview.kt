package dev.deepu.fast.core.pulls

import dev.deepu.fast.core.changes.Side
import dev.deepu.fast.core.wire.JsonReader
import dev.deepu.fast.core.wire.JsonWriter.quote

const val MAX_INLINE_COMMENTS = 100

enum class Verdict(val wire: String) {
  Comment("comment"), Approve("approve"), RequestChanges("request-changes")
}

data class ReviewAccess(
  val comment: Boolean = false,
  val reply: Boolean = false,
  val resolve: Boolean = false,
  val verdicts: Set<Verdict> = emptySet(),
  val inline: Boolean = false,
) {
  fun allowedBy(viewer: ReviewAccess) = ReviewAccess(
    comment && viewer.comment, reply && viewer.comment, resolve && viewer.resolve, verdicts intersect viewer.verdicts,
    inline && viewer.comment && verdicts.any { it in viewer.verdicts },
  )
}

internal fun JsonReader.reviewAccess(controls: ControlReader? = null): ReviewAccess {
  var comment = false
  var inline = false
  var reply = false
  var resolve = false
  var verdicts = emptySet<Verdict>()
  fields { field ->
    when (field) {
      "comment" -> comment = readBoolean()
      "inlineComment" -> inline = readBoolean()
      "reply" -> reply = readBoolean()
      "resolve" -> resolve = readBoolean()
      "verdicts" -> {
        val supported = items(64) { readString() }
        verdicts = Verdict.entries.filterTo(mutableSetOf()) { it.wire in supported }
      }
      else -> controls?.read(this, field, true) ?: skipValue()
    }
  }
  return ReviewAccess(comment, reply, resolve, verdicts, inline)
}

fun PullRequestActivity.thread(id: String) = reviewThreads.find { it.id == id } ?: overviewThreads.find { it.id == id }

data class InlineAnchor(
  val target: PullTarget,
  val path: String,
  val oldPath: String?,
  val oldLine: Int?,
  val newLine: Int?,
  val side: Side,
) {
  val line get() = if (side == Side.Old) oldLine else newLine

  init {
    require(path.isNotBlank() && path == path.trim() && (oldPath == null || oldPath.isNotBlank() && oldPath == oldPath.trim()))
    require(line != null && (oldLine == null || oldLine > 0) && (newLine == null || newLine > 0))
  }
}

data class InlineComment(val anchor: InlineAnchor, val body: String) {
  internal fun encode(out: StringBuilder) = with(out) {
    append("{\"path\":").append(quote(anchor.path))
    anchor.oldPath?.let { append(",\"oldPath\":").append(quote(it)) }
    append(",\"position\":{\"kind\":")
    when {
      anchor.oldLine == null -> append("\"added\"")
      anchor.newLine == null -> append("\"deleted\"")
      else -> append("\"context\",\"side\":").append(if (anchor.side == Side.Old) "\"left\"" else "\"right\"")
    }
    anchor.oldLine?.let { append(",\"oldLine\":").append(it) }
    anchor.newLine?.let { append(",\"newLine\":").append(it) }
    append("},\"body\":").append(quote(body)).append('}')
  }
}

sealed class PullWrite(val method: String) {
  data object Comment : PullWrite("pullRequests.comment")
  data class Reply(val thread: String) : PullWrite("pullRequests.replyToThread")
  data class Review(val verdict: Verdict, val headSha: String?, val comments: List<InlineComment> = emptyList()) : PullWrite("pullRequests.submitReview")
  data class Resolution(val thread: String, val resolved: Boolean) : PullWrite("pullRequests.setThreadResolution")
  data class Action(val target: PullTarget, val action: PullAction, val choice: PullMethod? = null) : PullWrite("pullRequests.runAction")
  data class Change(val target: PullTarget, val candidate: PullCandidate) :
    PullWrite(if (candidate.kind == null) "pullRequests.setLabels" else "pullRequests.requestReviewers")
  data class Viewed(val target: PullTarget, val path: String, val viewed: Boolean) : PullWrite("pullRequests.setFilesViewed")

  internal val message get() = this is Comment || this is Reply || this is Review

  fun validBody(body: String) = body.length <= 65536 && when (this) {
    is Review -> (verdict == Verdict.Approve || comments.isNotEmpty() || body.isNotBlank()) &&
      comments.size <= MAX_INLINE_COMMENTS && comments.all { it.body.isNotBlank() && it.body.length <= 65536 }
    Comment, is Reply -> body.isNotBlank()
    is Resolution -> true
    else -> body.isEmpty()
  }

  fun allowed(view: PullRequestView): Boolean {
    val target = view.target ?: return false
    if (!view.enabled) return false
    val access = view.access
    val controls = view.controls
    return when (this) {
      Comment -> access.comment
      is Review -> verdict in access.verdicts && headSha == target.headSha &&
        (comments.isEmpty() || access.inline && comments.all { it.anchor.target == target })
      is Reply -> access.reply && view.activity?.thread(thread) != null
      is Resolution -> access.resolve && view.activity?.thread(thread)?.let { it.canResolve && it.isResolved != resolved } == true
      is Action -> this.target == target && action in controls.actions &&
        (if (choice == null) controls.methods(action).isEmpty() else choice in controls.methods(action))
      is Change -> this.target == target && candidate.id.isNotBlank() && when (candidate.kind) {
        null -> controls.labels
        "user", "team" -> controls.reviewers
        else -> false
      }
      is Viewed -> this.target == target && controls.viewed && view.viewed != null &&
        (path in view.viewed) != viewed && view.diff?.files?.any { it.info.path == path } == true
    }
  }

  internal fun payload(ref: PullRequestRef, body: String, accountId: String? = null) = buildString {
    append(ref.payload(accountId = accountId).dropLast(1))
    if (message) append(",\"body\":").append(quote(body))
    when (val input = this@PullWrite) {
      Comment -> Unit
      is Reply -> append(",\"threadId\":").append(quote(input.thread))
      is Resolution -> append(",\"threadId\":").append(quote(input.thread)).append(",\"resolved\":").append(input.resolved)
      is Review -> {
        append(",\"verdict\":").append(quote(input.verdict.wire)).append(",\"comments\":[")
        input.comments.forEachIndexed { index, comment ->
          if (index > 0) append(',')
          comment.encode(this)
        }
        append("],\"expectedHeadSha\":").append(quote(requireNotNull(input.headSha)))
      }
      is Action -> {
        append(",\"action\":").append(quote(input.action.wire))
        append(",\"expectedHeadSha\":").append(quote(input.target.headSha))
        input.choice?.let {
          append(if (input.action == PullAction.UpdateBranch) ",\"updateMethod\":" else ",\"mergeMethod\":").append(quote(it.wire))
        }
      }
      is Change -> with(input.candidate) {
        if (kind == null) append(",\"labels\":[").append(quote(id)).append("],\"applied\":").append(!selected)
        else append(",\"reviewers\":[{\"id\":").append(quote(id)).append(",\"kind\":").append(quote(kind))
          .append("}],\"requested\":").append(!selected)
      }
      is Viewed -> append(",\"files\":[{\"path\":").append(quote(input.path)).append(",\"viewed\":").append(input.viewed).append("}]")
    }
    append('}')
  }
}

internal class PullSubmission(val action: PullWrite, val body: String, private val viewer: String?, previous: PullRequestActivity?) {
  private fun candidates(activity: PullRequestActivity?) = when (action) {
    is PullWrite.Reply -> activity?.thread(action.thread)?.comments
    else -> activity?.comments
  }

  private val existing = candidates(previous)?.mapTo(mutableSetOf()) { it.id }

  fun posted(activity: PullRequestActivity, refreshedViewer: String?): Boolean {
    if (existing == null || action is PullWrite.Review && action.comments.isNotEmpty()) return false
    val login = viewer ?: refreshedViewer ?: return false
    val text = body.trim()
    return candidates(activity).orEmpty().any { comment ->
      comment.id !in existing && login.equals(comment.author?.login, true) && comment.body.trim() == text &&
        when (action) {
          PullWrite.Comment -> comment.kind == "issue-comment"
          is PullWrite.Reply -> true
          is PullWrite.Review -> comment.kind == "review" && comment.reviewState == when (action.verdict) {
            Verdict.Approve -> "APPROVED"
            Verdict.RequestChanges -> "CHANGES_REQUESTED"
            Verdict.Comment -> "COMMENTED"
          }
          else -> false
        }
    }
  }
}
