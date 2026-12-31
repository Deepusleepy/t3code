package dev.deepu.fast.app.pulls

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import dev.deepu.fast.app.theme.Fast
import dev.deepu.fast.app.ui.*
import dev.deepu.fast.core.pulls.*
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

fun interface ThreadComments {
  suspend fun fetch(ref: PullRequestRef, threadId: String, cursor: String): CommentPage
}

data class CommentPage(val comments: List<PullRequestComment>, val nextCursor: String?)

internal class Replies {
  var visible by mutableIntStateOf(20)
  val pages = mutableStateMapOf<String, CommentPage>()
  val loading = mutableStateMapOf<String, Boolean>()
  val failed = mutableStateMapOf<String, Boolean>()

  suspend fun more(ref: PullRequestRef, thread: PullRequestReviewThread, transport: ThreadComments) {
    val id = thread.id
    val previous = pages[id] ?: CommentPage(thread.comments, thread.nextCommentsCursor)
    val cursor = previous.nextCursor ?: return
    if (loading[id] == true) return
    loading[id] = true
    failed.remove(id)
    try {
      val next = transport.fetch(ref, id, cursor)
      check(next.nextCursor != cursor)
      pages[id] = CommentPage((previous.comments + next.comments).distinctBy { it.id }, next.nextCursor)
    } catch (cancel: CancellationException) {
      throw cancel
    } catch (_: Exception) {
      failed[id] = true
    } finally {
      loading.remove(id)
    }
  }
}

@Composable
internal fun Discussion(view: PullRequestView, list: LazyListState, replies: Replies, transport: ThreadComments?) {
  val scope = rememberCoroutineScope()
  LazyColumn(
    state = list, contentPadding = PaddingValues(Fast.space.gutter),
    verticalArrangement = Arrangement.spacedBy(12.dp),
  ) {
    section(view, PullRequestSection.Activity, "Discussion")
    val activity = view.activity ?: return@LazyColumn
    val threads = activity.overviewThreads + activity.reviewThreads
    if (activity.commentsTruncated || activity.commentCount > activity.comments.size) {
      item { Banner("Some comments weren’t returned by this computer.") }
    }
    if (activity.reviewThreadsTruncated) item { Banner("Some review threads aren’t shown.") }
    if (activity.comments.isEmpty() && threads.isEmpty() && !activity.commentsTruncated && !activity.reviewThreadsTruncated) {
      item { EmptyState("No discussion yet", "Comments and reviews will appear here.", Modifier.fillMaxWidth()) }
    }
    items(minOf(replies.visible, activity.comments.size)) { Comment(activity.comments[it]) }
    if (replies.visible < activity.comments.size) item {
      FastButton("Load more comments", ButtonTone.Secondary, { replies.visible += 20 }, Modifier.fillMaxWidth())
    }
    threads.forEach { thread ->
      val page = replies.pages[thread.id] ?: CommentPage(thread.comments, thread.nextCommentsCursor)
      item { Heading(thread.heading()) }
      items(page.comments) { Comment(it) }
      if (page.nextCursor != null && transport != null) {
        item {
          if (replies.failed[thread.id] == true) Banner("Couldn’t load replies. Try again.")
          val busy = replies.loading[thread.id] == true
          FastButton(if (busy) "Loading replies…" else "Load more replies", ButtonTone.Secondary, {
            scope.launch { replies.more(view.ref, thread, transport) }
          }, Modifier.fillMaxWidth(), !busy)
        }
      } else if (page.comments.size < thread.commentCount || page.nextCursor != null) {
        item { Banner("Some replies aren’t shown.") }
      }
    }
  }
}

@Composable
private fun Comment(comment: PullRequestComment) {
  GroupedCard {
    Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
      val author = comment.author?.let { "@${it.login}" } ?: "Unknown author"
      val verdict = comment.reviewState?.lowercase()?.replace('_', ' ')?.replaceFirstChar { it.uppercase() }
      Txt(listOfNotNull(author, verdict).joinToString(" · "), Fast.type.footnoteMedium, Fast.colors.primaryText)
      if (comment.body.isNotBlank()) PullMarkdown(comment.body)
    }
  }
}
