package dev.deepu.fast.app.pulls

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
  val list = rememberLazyListState()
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
  if (diff == null) {
    if (problem != null && problem != PullRequestProblem.Unsupported) FastButton("Try again", ButtonTone.Secondary, { store.files() }, inset)
    return
  }
  val entries = remember(diff) {
    val entry = detail.entry
    val revision = Revision(entry.url, entry.baseBranch, detail.headSha, null, detail.headSha.orEmpty())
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
    if (diff.truncated) item("truncated") { Banner("Some changes are missing from this diff.", inset) }
    if (entries.isEmpty() && !diff.truncated) item("empty") { EmptyState("No files", "No changes in this comparison.") }
    entries.forEachIndexed { index, entry ->
      val file = entry.file
      val path = file.info.path
      val patch = file.patch
      stickyHeader("file-$index") {
        Row(Modifier.fillMaxWidth().background(Fast.colors.groupedCard).tap { entry.folded = !entry.folded }
          .semantics {
            stateDescription = if (entry.folded) "Collapsed" else "Expanded"
            onClick(label = if (entry.folded) "Expand file" else "Fold file", action = null)
          }
          .heightIn(min = Fast.size.touch).padding(12.dp), Arrangement.spacedBy(8.dp), Alignment.CenterVertically) {
          Icon(if (entry.folded) Glyphs.ChevronRight else Glyphs.ChevronDown, Fast.colors.iconMuted, Fast.size.iconSmall)
          Txt(file.label(), Fast.type.footnoteMedium, Fast.colors.foreground, Modifier.weight(1f))
          Txt("+${file.info.additions} −${file.info.deletions}", Fast.type.labelTnum, Fast.colors.foregroundMuted)
        }
      }
      if (entry.folded) return@forEachIndexed
      if (path in diff.withheldPaths) item("withheld-$index") {
        Txt("File withheld", Fast.type.footnote, Fast.colors.foregroundMuted, Modifier.padding(12.dp))
        if (diff.withheldFilesReadable && pages.current.path != path) {
          FastButton("Load file", ButtonTone.Secondary, { go(FilePages.Slice(path = path)) }, inset.semantics { contentDescription = "Load file $path" }, !loading)
        }
      } else if (patch == null || patch.omission != null) item("omitted-$index") {
        Txt((patch?.omission ?: Omission.Missing).words(), Fast.type.footnote, Fast.colors.foregroundMuted, Modifier.padding(12.dp))
      } else patch.hunks.forEachIndexed { h, hunk ->
        item("hunk-$index-$h") { Txt(hunk.header, Fast.type.captionMono, Fast.colors.foregroundMuted, Modifier.padding(12.dp)) }
        items(hunk.lines.size, key = { "line-$index-$h-$it" }, contentType = { "line" }) { row ->
          CodeLine(painter, entry, patch, hunk, hunk.lines[row], selected) { side, number ->
            selected = selected.tapped(entry, patch, hunk, side, number)
          }
        }
      }
    }
    diff.nextCursor?.takeIf { it != pages.current.cursor }?.let { cursor ->
      item("next") {
        FastButton("Next files", ButtonTone.Secondary, { go(FilePages.Slice(cursor)) },
          Modifier.fillMaxWidth().padding(Fast.space.gutter), !loading)
      }
    }
  }
}
