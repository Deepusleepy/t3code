package dev.deepu.fast.app.pulls

import dev.deepu.fast.app.review.ChangeCounts
import dev.deepu.fast.app.changes.HunkHeader
import dev.deepu.fast.app.design.FastPressFeedback as Press
import dev.deepu.fast.app.design.fastClickable
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.onClick
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.unit.dp
import dev.deepu.fast.app.changes.*
import dev.deepu.fast.app.theme.Fast
import dev.deepu.fast.app.theme.Glyphs
import dev.deepu.fast.app.theme.Icon
import dev.deepu.fast.app.ui.*
import dev.deepu.fast.core.changes.Omission
import dev.deepu.fast.core.changes.Repository
import dev.deepu.fast.core.changes.Revision
import dev.deepu.fast.core.changes.Side
import dev.deepu.fast.app.projects.SheetButton
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.ui.semantics.selected
import dev.deepu.fast.core.pulls.*
import dev.deepu.fast.core.pulls.PullRequestSection.Files

internal class FilePages {
  private var history by mutableStateOf(listOf(Slice()))
  private var pending by mutableStateOf<List<Slice>?>(null)
  val current get() = history.last()
  val hasPrevious get() = history.size > 1

  data class Slice(val cursor: String? = null, val path: String? = null)

  fun request(store: PullRequestsStore, next: Slice? = null) {
    val target = if (next == null) history.dropLast(1) else history + next
    if (target.isEmpty()) return
    pending = target
    store.files(target.last().cursor, target.last().path)
  }

  fun settle(success: Boolean) {
    if (success) pending?.let { history = it }
    pending = null
  }
}

@Composable
internal fun PullFiles(store: PullRequestsStore, view: PullRequestView, pages: FilePages) {
  val detail = view.detail
  val diff = view.diff
  val loading = Files in view.loading
  val problem = view.problems[Files]
  val target = view.target
  val list = rememberLazyListState()
  val viewed = view.viewed
  val tracking = view.controls.viewed
  val canAnnotate = view.canAnnotate && !view.writing
  var editing by remember(target) { mutableStateOf<InlineAnchor?>(null) }
  val threads = remember(view.activity) {
    view.activity?.reviewThreads.orEmpty().filter { !it.isOutdated && it.line != null }
      .groupBy { LineKey(it.path, it.side, it.line) }
  }
  val drafts = remember(view.inlineComments) {
    view.inlineComments.associateBy { LineKey(it.anchor.path, it.anchor.side, it.anchor.line) }
  }
  LaunchedEffect(target, tracking) {
    if (tracking) store.loadViewed()
  }
  val painter = rememberPainter()
  var selected by remember(diff) { mutableStateOf<Selection?>(null) }
  LaunchedEffect(diff, loading, problem, detail?.supportsDiff) {
    if (!loading) {
      pages.settle(problem == null)
      if (diff == null && problem == null && detail?.supportsDiff == true) store.files()
    }
  }
  if (detail == null) {
    LazyColumn(contentPadding = PaddingValues(Fast.space.gutter)) { section(view, PullRequestSection.Detail, "Files") }
    return
  }
  val inset = Modifier.padding(horizontal = Fast.space.gutter, vertical = 6.dp)
  if (!detail.supportsDiff) {
    Banner("This computer doesn’t provide pull request diffs.", inset)
    return
  }
  if (loading) SteppedShimmer("Loading files…", Fast.type.footnote, inset)
  if (problem != null) Banner("Files · ${problem.words()}", inset)
  if (problem != null && problem != PullRequestProblem.Unsupported && (diff == null || problem == PullRequestProblem.Stale)) {
    FastButton("Try again", ButtonTone.Secondary, { store.files() }, inset)
  }
  if (diff == null) return
  if (tracking && PullRequestSection.Viewed in view.problems) {
    FastButton("Reload viewed files", ButtonTone.Secondary, store::loadViewed, inset)
  }
  editing?.let { anchor ->
    InlineEditor(anchor, view.inlineComments.find { it.anchor == anchor }?.body, canAnnotate,
      { editing = null }, { store.inline(anchor, it) })
  }
  view.access.verdicts.firstOrNull()?.let { verdict ->
    if (drafts.isNotEmpty()) ReviewButton(store, view, verdict, Modifier.fillMaxWidth().padding(horizontal = Fast.space.gutter))
  }
  val entries = remember(diff) {
    val entry = detail.entry
    val revision = Revision(entry.url, entry.baseBranch, diff.headSha, null, diff.headSha.orEmpty())
    val repo = Repository(entry.key.repository, "", "", revision, diff.files)
    diff.files.map { Entry(repo, it) }
  }
  fun go(next: FilePages.Slice? = null) {
    list.requestScrollToItem(0)
    pages.request(store, next)
  }
  if (pages.hasPrevious) {
    FastButton(if (pages.current.path == null) "Previous files" else "Back to files", ButtonTone.Secondary,
      { go() }, Modifier.padding(horizontal = Fast.space.gutter), !loading)
  }
  LazyColumn(state = list, contentPadding = PaddingValues(vertical = 12.dp)) {
    if (diff.truncated) item("truncated", contentType = "truncated") { Banner("Some changes are missing from this diff.", inset) }
    if (entries.isEmpty() && !diff.truncated) item("empty", contentType = "empty") { EmptyState("No files", "No changes in this comparison.") }
    entries.forEachIndexed { index, entry ->
      val file = entry.file
      val path = file.info.path
      val patch = file.patch
      stickyHeader("file-$index", contentType = "file") {
        Row(Modifier.fillMaxWidth().background(Fast.colors.groupedCard).fastClickable(Press.Row) { entry.folded = !entry.folded }
          .semantics {
            stateDescription = if (entry.folded) "Collapsed" else "Expanded"
            onClick(label = if (entry.folded) "Expand file" else "Fold file", action = null)
          }
          .heightIn(min = Fast.size.touch).padding(12.dp), Arrangement.spacedBy(8.dp), Alignment.CenterVertically) {
          Icon(if (entry.folded) Glyphs.ChevronRight else Glyphs.ChevronDown, Fast.colors.iconMuted, Fast.size.iconSmall)
          Txt(file.label(), Fast.type.footnoteMedium, Fast.colors.foreground, Modifier.weight(1f))
          ChangeCounts(file.info.additions, file.info.deletions)
          if (tracking && target != null && viewed != null) {
            val marked = path in viewed
            Pressable({ store.write(view.ref, PullWrite.Viewed(target, path, !marked)) },
              Modifier.heightIn(min = Fast.size.touch).semantics { this.selected = marked },
              enabled = !view.writing && !view.needsRefresh && !loading,
              label = if (marked) "Mark $path unviewed" else "Mark $path viewed") {
              Txt(if (marked) "✓ Viewed" else "Viewed", Fast.type.footnoteMedium,
                if (marked) Fast.colors.primaryText else Fast.colors.foregroundMuted, Modifier.padding(6.dp))
            }
          }
        }
      }
      if (entry.folded) return@forEachIndexed
      if (path in diff.withheldPaths) item("withheld-$index", contentType = "withheld") {
        Txt("File withheld", Fast.type.footnote, Fast.colors.foregroundMuted, Modifier.padding(12.dp))
        if (diff.withheldFilesReadable && pages.current.path != path) {
          FastButton("Load file", ButtonTone.Secondary, { go(FilePages.Slice(path = path)) }, inset.semantics { contentDescription = "Load file $path" }, !loading)
        }
      } else if (patch == null || patch.omission != null) item("omitted-$index", contentType = "omitted") {
        Txt((patch?.omission ?: Omission.Missing).words(), Fast.type.footnote, Fast.colors.foregroundMuted, Modifier.padding(12.dp))
      } else patch.hunks.forEachIndexed { h, hunk ->
        item("hunk-$index-$h", contentType = "hunk") { HunkHeader(hunk.header) }
        items(hunk.lines.size, key = { "line-$index-$h-$it" }, contentType = { "line" }) { row ->
          val line = hunk.lines[row]
          CodeLine(painter, entry, patch, hunk, line, selected) { side, number ->
            if (canAnnotate && target != null && (drafts.size < MAX_INLINE_COMMENTS || LineKey(path, side, number) in drafts) &&
              path.isNotBlank() &&
              path == path.trim() && (patch.previous == null || patch.previous?.trim() == patch.previous)) {
              editing = InlineAnchor(target, path, patch.previous, line.old, line.new, side)
            } else selected = selected.tapped(entry, patch, hunk, side, number)
          }
          if (threads.isNotEmpty() || drafts.isNotEmpty()) for (side in Side.entries) {
            val key = LineKey(path, side, line.number(side) ?: continue)
            drafts[key]?.let { draft ->
              Pressable({ editing = draft.anchor }, Modifier.fillMaxWidth(), enabled = canAnnotate) {
                Txt("Draft · $side · ${draft.body}", Fast.type.footnoteMedium, Fast.colors.primaryText,
                  Modifier.fillMaxWidth().padding(12.dp), maxLines = 3)
              }
            }
            threads[key]?.forEach { thread ->
              Column(inset, verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Txt("$side · ${thread.heading()}", Fast.type.footnoteMedium, Fast.colors.foregroundMuted)
                thread.comments.firstOrNull()?.let { Comment(it) }
                if (thread.commentCount > 1 || thread.nextCommentsCursor != null) {
                  FastButton("View discussion", ButtonTone.Secondary, { store.tab(PullTab.Discussion) })
                }
              }
            }
          }
        }
      }
    }
    diff.nextCursor?.takeIf { it != pages.current.cursor }?.let { cursor ->
      item("next", contentType = "next") {
        FastButton("Next files", ButtonTone.Secondary, { go(FilePages.Slice(cursor)) },
          Modifier.fillMaxWidth().padding(Fast.space.gutter), !loading)
      }
    }
  }
}

private data class LineKey(val path: String?, val side: Side, val line: Int?)

internal val InlineAnchor.label get() = "$path · $side line $line"

@Composable
private fun InlineEditor(anchor: InlineAnchor, previous: String?, enabled: Boolean, close: () -> Unit, save: (String?) -> Unit) {
  var body by remember(anchor) { mutableStateOf(previous.orEmpty()) }
  FastSheet(true, close) {
    Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(16.dp),
      verticalArrangement = Arrangement.spacedBy(12.dp)) {
      Heading(if (previous == null) "Add inline comment" else "Edit inline comment")
      Txt(anchor.label, Fast.type.footnoteMono, Fast.colors.foregroundMuted)
      PullTextField("Inline comment", body, { if (it.length <= 65536) body = it }, enabled)
      SheetButton("Save draft", { save(body); close() }, enabled = enabled && body.isNotBlank())
      if (previous != null) SheetButton("Remove draft", { save(null); close() }, ButtonTone.Danger, enabled)
      SheetButton("Cancel", close, ButtonTone.Secondary)
    }
  }
}
