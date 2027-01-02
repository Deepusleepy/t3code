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
internal fun Discussion(store: PullRequestsStore, view: PullRequestView, list: LazyListState, replies: Replies, transport: ThreadComments?) {
  val scope = rememberCoroutineScope()
  val activity = view.activity
  val threads = remember(activity) { activity?.let { it.overviewThreads + it.reviewThreads }.orEmpty() }
  val pages = replies.pages.toMap()
  val standalone = remember(activity, pages) {
    val threaded = buildSet {
      for (thread in threads) {
        (pages[thread.id]?.comments ?: thread.comments).mapTo(this) { it.id }
      }
    }
    activity?.comments.orEmpty().filterNot { it.id in threaded }.distinctBy { it.id }
  }
  LazyColumn(
    state = list, contentPadding = PaddingValues(Fast.space.gutter),
    verticalArrangement = Arrangement.spacedBy(12.dp),
  ) {
    reviewActions(store, view)
    section(view, PullRequestSection.Activity, "Discussion")
    if (activity == null) return@LazyColumn
    val incomplete = activity.commentsTruncated || activity.commentCount > activity.comments.size
    if (incomplete) item("missing-comments", contentType = "banner") { Banner("Some comments weren’t returned by this computer.") }
    if (activity.reviewThreadsTruncated) item("missing-threads", contentType = "banner") { Banner("Some review threads aren’t shown.") }
    if (standalone.isEmpty() && threads.isEmpty() && !incomplete && !activity.reviewThreadsTruncated) {
      item("empty", contentType = "empty") { EmptyState("No discussion yet", "Comments and reviews will appear here.", Modifier.fillMaxWidth()) }
    }
    items(minOf(replies.visible, standalone.size), key = { "comment:${standalone[it].id}" }, contentType = { "comment" }) { Comment(standalone[it]) }
    if (replies.visible < standalone.size) item("more-comments", contentType = "more") {
      FastButton("Load more comments", ButtonTone.Secondary, { replies.visible += 20 }, Modifier.fillMaxWidth())
    }
    threads.forEach { thread ->
      val page = pages[thread.id] ?: CommentPage(thread.comments, thread.nextCommentsCursor)
      item("thread:${thread.id}", contentType = "thread") { Heading(thread.heading()) }
      items(page.comments, key = { "reply:${thread.id}:${it.id}" }, contentType = { "comment" }) { Comment(it) }
      if (view.access.reply || view.access.resolve && thread.canResolve) item("actions:${thread.id}", contentType = "actions") {
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
          if (view.access.reply) FastButton("Reply", ButtonTone.Secondary,
            { store.compose(PullWrite.Reply(thread.id)) }, Modifier.weight(1f), !view.writing)
          if (view.access.resolve && thread.canResolve) {
            FastButton(if (thread.isResolved) "Reopen" else "Resolve", ButtonTone.Secondary,
              { store.write(view.ref, PullWrite.Resolution(thread.id, !thread.isResolved)) }, Modifier.weight(1f), !view.writing && !view.needsRefresh)
          }
        }
      }
      if (page.nextCursor != null && transport != null) {
        item("more:${thread.id}", contentType = "more") {
          if (replies.failed[thread.id] == true) Banner("Couldn’t load replies. Try again.")
          val busy = replies.loading[thread.id] == true
          FastButton(if (busy) "Loading replies…" else "Load more replies", ButtonTone.Secondary, {
            scope.launch { replies.more(view.ref, thread, transport) }
          }, Modifier.fillMaxWidth(), !busy)
        }
      } else if (page.comments.size < thread.commentCount || page.nextCursor != null) {
        item("hidden:${thread.id}", contentType = "banner") { Banner("Some replies aren’t shown.") }
      }
    }
  }
}

@Composable
@NonRestartableComposable
internal fun Comment(comment: PullRequestComment) {
  GroupedCard {
    Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
      val author = comment.author?.let { "@${it.login}" } ?: "Unknown author"
      val verdict = comment.reviewState?.lowercase()?.replace('_', ' ')?.replaceFirstChar { it.uppercase() }
      Txt(listOfNotNull(author, verdict).joinToString(" · "), Fast.type.footnoteMedium, Fast.colors.primaryText)
      if (comment.body.isNotBlank()) PullMarkdown(comment.body)
    }
  }
}
