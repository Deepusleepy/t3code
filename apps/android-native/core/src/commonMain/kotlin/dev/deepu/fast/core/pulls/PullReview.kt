package dev.deepu.fast.core.pulls

import dev.deepu.fast.core.wire.JsonReader
import dev.deepu.fast.core.wire.JsonWriter.quote

enum class Verdict(val wire: String) {
  Comment("comment"), Approve("approve"), RequestChanges("request-changes")
}

data class ReviewAccess(
  val comment: Boolean = false,
  val reply: Boolean = false,
  val resolve: Boolean = false,
  val verdicts: Set<Verdict> = emptySet(),
) {
  fun allowedBy(viewer: ReviewAccess) = ReviewAccess(
    comment && viewer.comment, reply && viewer.comment, resolve && viewer.resolve, verdicts intersect viewer.verdicts,
  )
}

internal fun JsonReader.reviewAccess(): ReviewAccess {
  var comment = false
  var reply = false
  var resolve = false
  var verdicts = emptySet<Verdict>()
  fields { field ->
    when (field) {
      "comment" -> comment = readBoolean()
      "reply" -> reply = readBoolean()
      "resolve" -> resolve = readBoolean()
      "verdicts" -> {
        val supported = items(64) { readString() }
        verdicts = Verdict.entries.filterTo(mutableSetOf()) { it.wire in supported }
      }
      else -> skipValue()
    }
  }
  return ReviewAccess(comment, reply, resolve, verdicts)
}

fun PullRequestActivity.thread(id: String) = reviewThreads.find { it.id == id } ?: overviewThreads.find { it.id == id }

sealed class PullWrite(val method: String) {
  data object Comment : PullWrite("pullRequests.comment")
  data class Reply(val thread: String) : PullWrite("pullRequests.replyToThread")
  data class Review(val verdict: Verdict, val headSha: String?) : PullWrite("pullRequests.submitReview")
  data class Resolution(val thread: String, val resolved: Boolean) : PullWrite("pullRequests.setThreadResolution")

  fun validBody(body: String) = body.length <= 65536 && (this is Resolution ||
    this is Review && verdict == Verdict.Approve || body.isNotBlank())

  fun allowed(view: PullRequestView): Boolean {
    val detail = view.detail ?: return false
    val access = view.access
    return when (this) {
      Comment -> access.comment
      is Review -> verdict in access.verdicts && headSha == detail.headSha
      is Reply -> access.reply && view.activity?.thread(thread) != null
      is Resolution -> access.resolve && view.activity?.thread(thread)?.let { it.canResolve && it.isResolved != resolved } == true
    }
  }

  internal fun payload(ref: PullRequestRef, body: String) = buildString {
    append(ref.payload().dropLast(1))
    if (this@PullWrite !is Resolution) append(",\"body\":").append(quote(body))
    when (val input = this@PullWrite) {
      Comment -> Unit
      is Reply -> append(",\"threadId\":").append(quote(input.thread))
      is Resolution -> append(",\"threadId\":").append(quote(input.thread)).append(",\"resolved\":").append(input.resolved)
      is Review -> {
        append(",\"verdict\":").append(quote(input.verdict.wire)).append(",\"comments\":[]")
        input.headSha?.let { append(",\"expectedHeadSha\":").append(quote(it)) }
      }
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
    if (existing == null) return false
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
          is PullWrite.Resolution -> false
        }
    }
  }
}
