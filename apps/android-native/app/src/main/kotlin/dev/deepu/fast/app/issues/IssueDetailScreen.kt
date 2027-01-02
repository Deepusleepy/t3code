package dev.deepu.fast.app.issues

import dev.deepu.fast.app.settings.PushedPage
import dev.deepu.fast.app.review.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.Saver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import dev.deepu.fast.app.pulls.PullMarkdown
import dev.deepu.fast.app.theme.Fast
import dev.deepu.fast.app.theme.Glyphs
import dev.deepu.fast.app.theme.Icon
import dev.deepu.fast.app.ui.*
import dev.deepu.fast.core.ThreadRef
import dev.deepu.fast.core.issues.*

internal enum class Editor { Edit, State, Assignees, Labels, Comment }

private val draftEditor = Saver<Editor?, String>(
  save = { editor -> editor?.takeIf { it == Editor.Edit || it == Editor.Comment }?.name },
  restore = Editor::valueOf,
)

@Composable
fun IssueDetailScreen(
  store: IssuesStore,
  view: IssueView,
  computer: String?,
  onOpenPull: (IssueRef, IssueReference) -> Unit,
  onOpenThread: (ThreadRef) -> Unit,
) = PushedPage(store::dismiss) {
  val detail = view.detail
  var editor by rememberSaveable(view.ref, view.saved, stateSaver = draftEditor) { mutableStateOf<Editor?>(null) }
  fun action(field: Editor, permission: String): (() -> Unit)? {
    if (!view.allows(permission) || view.busy) return null
    return {
      editor = field
      if (field == Editor.Labels || field == Editor.Assignees) store.candidates()
    }
  }
  Column(Modifier.fillMaxSize()) {
    ToolHeader(detail?.entry?.displayKey ?: view.ref.key, detail?.entry?.ref?.scope?.scope ?: computer, store::dismiss) {
      DetailMore("Refresh issue", !view.busy, store::refreshDetail) { close ->
        action(Editor.Edit, "edit")?.let { edit -> FastMenuItem("Edit issue") { close(); edit() } }
        if (!computer.isNullOrBlank()) Txt(computer, Fast.type.footnote, Fast.colors.foregroundMuted, Modifier.padding(12.dp))
      }
    }
    val timeline = remember(detail) { detail?.timeline.orEmpty() }
    LazyColumn(Modifier.weight(1f), contentPadding = PaddingValues(Fast.space.gutter),
      verticalArrangement = Arrangement.spacedBy(12.dp)) {
      if (!view.online) item("offline", "notice") { Notice("Reconnecting to the computer…") }
      if (IssueSection.Detail in view.loading) item("loading", "loading") { SteppedShimmer("Loading issue…", Fast.type.footnote) }
      view.problems[IssueSection.Detail]?.let { item("detail-error", "notice") { Notice(it.words()) } }
      view.problems[IssueSection.Write]?.let { item("write-error", "notice") { Notice(it.words()) } }
      if (detail == null) return@LazyColumn
      val entry = detail.entry
      item("overview", "overview") {
        GroupedCard {
          Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            IssueHeader(entry)
            entry.author?.let { Txt("Opened by @${it.login}", Fast.type.footnote, Fast.colors.foregroundMuted) }
            if (detail.body.isBlank()) Txt("No description", Fast.type.body, Fast.colors.foregroundMuted)
            else PullMarkdown(detail.body)
          }
          if (view.allows("edit")) {
            GroupedDivider()
            GroupedRow("Edit issue", onClick = action(Editor.Edit, "edit"))
          }
        }
      }
      if (view.readOnly) item("read-only", "notice") { Notice("This issue is read-only.") }
      item("actions", "actions") {
        GroupedCard {
          val moves = detail.states.filter { it.name != entry.state.name }
          if (view.allows("setState") && moves.isNotEmpty()) {
            val title = when {
              moves.all { it.category == IssueCategory.Closed } && entry.state.category == IssueCategory.Open -> "Close issue"
              moves.all { it.category == IssueCategory.Open } && entry.state.category == IssueCategory.Closed -> "Reopen issue"
              else -> "Change state"
            }
            GroupedRow(title, onClick = action(Editor.State, "setState"))
            GroupedDivider()
          }
          GroupedRow("Assignees", subtitle = entry.assignees.joinToString { "@${it.actor.login}" }.ifEmpty { "Unassigned" },
            onClick = action(Editor.Assignees, "assignees"))
          GroupedDivider()
          GroupedRow("Labels", subtitle = entry.labels.joinToString { it.name }.ifEmpty { "No labels" },
            onClick = action(Editor.Labels, "labels"))
        }
      }
      items(detail.linkedPullRequests, key = { "pull:${it.reference.url}" }, contentType = { "pull" }) { pull ->
        val ref = pull.reference
        val status = if (pull.isDraft) "Draft" else pull.state.replaceFirstChar { it.uppercase() }
        GroupedCard {
          GroupedRow(pull.title, subtitle = "${ref.repository} #${ref.number} · $status" + if (pull.closesIssue) " · Closes issue" else "",
            onClick = { onOpenPull(view.ref, ref) })
        }
      }
      view.problems[IssueSection.Threads]?.let { item("threads-error", "notice") { Notice("Linked chats · ${it.words()}") } }
      items(view.threads, key = { "chat:${it.ref.threadId.value}" }, contentType = { "chat" }) { thread ->
        GroupedCard {
          GroupedRow(thread.title.ifBlank { "Linked chat" }, subtitle = if (thread.settled) "Settled chat" else "Linked chat",
            leading = { Icon(Glyphs.Message, Fast.colors.primaryText, Fast.size.iconSmall) },
            onClick = { onOpenThread(thread.ref) })
        }
      }
      item("activity", "heading") { Txt("Activity", Fast.type.bodyBold, Fast.colors.foreground) }
      if (detail.commentsUnavailable) item("unavailable", "notice") { Notice("Comments unavailable. Refresh to try again.") }
      view.problems[IssueSection.Comments]?.let { item("comments-error", "notice") { Notice(it.words()) } }
      if (detail.commentsCursor != null) item("more", "more") {
        when {
          !detail.canLoadComments -> Notice("Showing the most recent comments.")
          IssueSection.Comments in view.loading -> SteppedShimmer("Loading comments…", Fast.type.footnote)
          else -> FastButton("Load older comments", ButtonTone.Secondary, store::moreComments, Modifier.fillMaxWidth(), !view.busy)
        }
      }
      if (timeline.isEmpty() && !detail.commentsUnavailable) item("empty", "empty") { Txt("No activity yet", Fast.type.body, Fast.colors.foregroundMuted) }
      items(timeline, key = { (if (it is IssueEvent) "event:" else "comment:") + it.id }, contentType = { it::class }) { activity ->
        ActivityItem(activity) { onOpenPull(view.ref, it) }
      }
    }
    if (view.allows("comment")) {
      FastButton("Add comment", ButtonTone.Primary, { editor = Editor.Comment },
        Modifier.fillMaxWidth().padding(horizontal = Fast.space.gutter, vertical = 8.dp), !view.busy)
    }
  }
  if (detail != null) editor?.let { field ->
    IssueEditor(field, view, detail, store) {
      store.clearCandidates()
      editor = null
    }
  }
}

@Composable
@NonRestartableComposable
private fun ActivityItem(activity: IssueActivity, open: (IssueReference) -> Unit) {
  val at = activity.createdAt
  val time = if (at.isPresent) Format.messageTime(at.epochMs, System.currentTimeMillis(), true) else null
  when (activity) {
    is IssueComment -> GroupedCard {
      Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        val author = activity.author?.let { "@${it.login}" } ?: "Unknown author"
        val audience = if (activity.internal) "Internal note" else null
        Txt(listOfNotNull(author, time, audience).joinToString(" · "), Fast.type.footnoteMedium, Fast.colors.foregroundMuted)
        PullMarkdown(activity.body)
      }
    }
    is IssueEvent -> {
      val ref = activity.reference
      val actor = activity.actor?.let { "@${it.login}" } ?: "Someone"
      val verb = when (activity.kind) {
        "state-changed" -> "changed state to"
        "renamed" -> "renamed the issue to"
        "referenced" -> "referenced this issue"
        else -> activity.kind
      }
      val text = listOfNotNull(actor, verb, activity.detail, ref?.let { "${it.repository} #${it.number}" }).joinToString(" ")
      val click = if (ref?.pullRequest == true) Modifier.tap { open(ref) } else Modifier
      Txt(listOfNotNull(text, time).joinToString(" · "), Fast.type.footnote, Fast.colors.foregroundMuted,
        Modifier.fillMaxWidth().then(click).heightIn(min = 48.dp).padding(vertical = 12.dp))
    }
  }
}
