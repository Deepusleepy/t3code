package dev.deepu.fast.app.changes

import dev.deepu.fast.app.settings.DetailSheet
import dev.deepu.fast.app.search.GlassSearchBar
import dev.deepu.fast.app.search.searchProgress
import dev.deepu.fast.app.design.FastGeometry
import dev.deepu.fast.app.thread.LocalDraftTargets
import android.content.ComponentCallbacks2
import android.content.res.Configuration
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.semantics.*
import androidx.compose.ui.draw.clip
import androidx.compose.foundation.shape.CircleShape
import dev.deepu.fast.app.theme.Icon
import dev.deepu.fast.app.review.*
import dev.deepu.fast.app.design.FastPressFeedback as Press
import dev.deepu.fast.app.design.fastClickable
import dev.deepu.fast.core.files.SourceColors
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import dev.deepu.fast.app.details.visibleTools
import dev.deepu.fast.app.files.*
import dev.deepu.fast.app.theme.Fast
import dev.deepu.fast.app.theme.Glyphs
import dev.deepu.fast.app.ui.*
import dev.deepu.fast.core.changes.*
import dev.deepu.fast.core.files.Workspace
import dev.deepu.fast.core.runtime.T3Core
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch

@Composable
fun ChangesScreen(core: T3Core, workspace: Workspace, initialScope: ChangeScope, onBack: () -> Unit, onQuoted: () -> Unit) {
  key(core, workspace, initialScope) {
    var scope by remember { mutableStateOf(initialScope) }
    var refresh by remember { mutableIntStateOf(0) }
    val targets = LocalDraftTargets.current
    val visible = visibleTools(core, workspace.ref, keepAcrossPause = true)
    val tools = visible.tools
    val retry = { refresh += 1 }
    Column(Modifier.fillMaxSize().background(Fast.colors.screen).navigationBarsPadding().imePadding()) {
      var progress by remember(scope, refresh) { mutableStateOf<String?>(null) }
      var searching by remember { mutableStateOf(false) }
      var query by remember { mutableStateOf("") }
      val reveal = searchProgress(searching) { query = "" }
      PageOverlay {
        if (searching || reveal.value > 0f) {
          Box(Modifier.fillMaxWidth().padding(top = appBarTop()).height(FastGeometry.threadHeader)
            .padding(horizontal = 12.dp), contentAlignment = Alignment.Center) {
            GlassSearchBar(query, { query = it }, "Search changes", searching, reveal, { searching = false })
          }
        } else {
          ToolHeader("Changes", progress ?: visible.host, onBack, actionCount = 2, groupedActions = true) {
            IconButton(Glyphs.Refresh, "Refresh changes", retry, Modifier.weight(1f))
            IconButton(Glyphs.Search, "Search changes", { searching = true }, Modifier.weight(1f))
          }
        }
      }
      val notice = Modifier.padding(top = appBarTop() + FastGeometry.threadHeader)
      val usable = tools != null && tools.workspace(workspace.thread) == workspace
      key(tools, usable, scope, refresh) {
        var trimmed by remember { mutableStateOf(false) }
        if (usable) OnMemoryPressure { trimmed = true }
        val changes = remember { if (tools != null && usable) Changes(tools, workspace) else null }
        if (trimmed) Notice("Changes were cleared to free memory.", notice, action = "Reload", onAction = retry)
        else if (changes == null || tools == null) Notice((if (tools == null) Problem.Offline else Problem.Stale).words(), notice, action = "Try again", onAction = retry)
        else ScopeView(changes, query, scope, { scope = it }, retry, { progress = it }) { quote ->
          if (tools.workspace(workspace.thread) == workspace && (targets?.append(core, workspace.ref, quote) ?: core.addToDraft(workspace.ref, quote))) {
            onQuoted()
            true
          } else false
        }
      }
    }
  }
}

@Composable
private fun OnMemoryPressure(clear: () -> Unit) {
  val app = LocalContext.current.applicationContext
  DisposableEffect(app) {
    val callbacks = object : ComponentCallbacks2 {
      override fun onConfigurationChanged(newConfig: Configuration) = Unit
      override fun onLowMemory() = clear()
      override fun onTrimMemory(level: Int) {
        if (level == ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW ||
          level == ComponentCallbacks2.TRIM_MEMORY_RUNNING_CRITICAL ||
          level >= ComponentCallbacks2.TRIM_MEMORY_BACKGROUND) clear()
      }
    }
    app.registerComponentCallbacks(callbacks)
    onDispose { app.unregisterComponentCallbacks(callbacks) }
  }
}

@Composable
@OptIn(ExperimentalLayoutApi::class)
private fun ScopeView(changes: Changes, query: String, scope: ChangeScope, select: (ChangeScope) -> Unit, retry: () -> Unit, progress: (String) -> Unit, append: (String) -> Boolean) {
  var turns by remember { mutableStateOf(emptyList<Turn>()) }
  var chooseTurn by remember { mutableStateOf(false) }
  val result by produceState<Read<Review>?>(null) {
    if (scope is ChangeScope.Turn) {
      when (val reply = changes.turns()) {
        is Read.Failed -> { value = reply; return@produceState }
        is Read.Ready -> turns = reply.value
      }
    }
    value = changes.open(scope, turns)
  }
  val selected = (scope as? ChangeScope.Turn)?.number ?: turns.firstOrNull()?.number
  val index = when (scope) {
    is ChangeScope.Turn -> 0
    ChangeScope.Uncommitted -> 1
    ChangeScope.Branch -> 2
  }
  val header = appBarTop() + FastGeometry.threadHeader
  val top = header + 54.dp
  PageOverlay {
    ToolSegments(listOf(selected?.let { "Turn $it ▾" } ?: "Turn", "Uncommitted", "Branch"), index,
      Modifier.fillMaxWidth().padding(start = 16.dp, end = 16.dp, top = header)) {
      when (it) {
        0 -> if (turns.isEmpty()) select(ChangeScope.Turn()) else chooseTurn = !chooseTurn
        1 -> select(ChangeScope.Uncommitted)
        2 -> select(ChangeScope.Branch)
      }
    }
  }
  Box(Modifier.fillMaxSize()) {
    when (val read = result) {
      null -> Notice("Loading changes…", Modifier.padding(top = top))
      is Read.Failed -> Notice(read.problem.words(), Modifier.padding(top = top), action = "Try again", onAction = retry)
      is Read.Ready -> ReviewList(changes, read.value, query, top, progress, append)
    }
    if (chooseTurn) {
      Picker("Choose turn", turns.size, { "Turn ${turns[it].number}" }, { chooseTurn = false }) {
        chooseTurn = false
        select(ChangeScope.Turn(turns[it].number))
      }
    }
  }
}

@Composable
private fun Picker(title: String, count: Int, label: (Int) -> String, close: () -> Unit, pick: (Int) -> Unit) {
  DetailSheet(title, close) {
    LazyColumn(Modifier.padding(horizontal = Fast.space.gutter)) {
      items(count, key = { it }, contentType = { "choice" }) { i ->
        Txt(label(i), Fast.type.footnote, Fast.colors.foreground, Modifier.fillMaxWidth().fastClickable(Press.Row) { pick(i) }.heightIn(min = Fast.size.touch).padding(vertical = Fast.space.unit * 3))
      }
    }
  }
}

internal class Entry(val repo: Repository, val file: ChangeFile) {
  var colors by mutableStateOf(SourceColors.NONE)
  var wordDiffs by mutableStateOf<Map<Int, List<IntRange>>>(emptyMap())
  var wordDiffsPatch: Patch? = null
  var wordDiffsStarted: Patch? = null
  var offset by mutableFloatStateOf(0f)
  var folded by mutableStateOf(false)
  var viewed by mutableStateOf(false)
  var loaded by mutableStateOf<Read<Patch>?>(null)
  val patch get() = file.patch ?: (loaded as? Read.Ready)?.value
  val count get() = if (folded) 1 else 1 + (patch?.hunks?.sumOf { it.lines.size + 1 } ?: 0).coerceAtLeast(1)
}

private class PatchCache {
  private val retained = linkedMapOf<Entry, Int>()
  private var bytes = 0

  fun keep(entry: Entry, result: Read<Patch>) {
    entry.loaded = result
    if (result !is Read.Ready) return
    val size = result.value.bytes
    bytes += size - (retained.remove(entry) ?: 0)
    retained[entry] = size
    while (bytes > 12 * 1024 * 1024 && retained.size > 1) {
      val oldest = retained.keys.first()
      bytes -= retained.remove(oldest)!!
      oldest.loaded = null
      oldest.colors = SourceColors.NONE
      oldest.wordDiffs = emptyMap()
      oldest.wordDiffsPatch = null
      oldest.wordDiffsStarted = null
    }
  }
}

@Composable
private fun ReviewList(changes: Changes, review: Review, query: String, top: Dp, progress: (String) -> Unit, append: (String) -> Boolean) {
  val all = remember(review) { review.repositories.flatMap { repo -> repo.files.map { Entry(repo, it) } } }
  val entries = remember(all, query) {
    val term = query.trim()
    if (term.isEmpty()) all else all.filter { it.file.label().contains(term, ignoreCase = true) }
  }
  val viewed = entries.count { it.viewed }
  SideEffect { progress("$viewed of ${entries.size} viewed") }
  val added = remember(entries) { entries.sumOf { it.file.info.additions } }
  val removed = remember(entries) { entries.sumOf { it.file.info.deletions } }
  val files = rememberLazyListState()
  val matches = rememberLazyListState()
  val list = if (query.isBlank()) files else matches
  LaunchedEffect(query) { if (query.isNotBlank()) matches.scrollToItem(0) }
  val cache = remember { PatchCache() }
  var jumping by remember { mutableStateOf(false) }
  var selection by remember { mutableStateOf<Selection?>(null) }
  val scope = rememberCoroutineScope()
  val theme = Fast.theme
  val painter = rememberPainter()
  if (entries.isEmpty()) {
    Notice(if (query.isNotBlank()) "No matching files" else if (review.truncated) "The host returned an incomplete comparison." else "No changes", Modifier.padding(top = top))
    return
  }
  Box(Modifier.fillMaxSize()) {
    Column {
      LazyColumn(Modifier.weight(1f).fillMaxWidth(), state = list, contentPadding = PaddingValues(top = top)) {
        item("summary") {
          Row(Modifier.fillMaxWidth().padding(horizontal = theme.space.gutter), horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
            Txt(if (entries.size == 1) "1 file" else "${entries.size} files", theme.type.labelMedium, theme.colors.foregroundMuted)
            ChangeCounts(added, removed)
            Spacer(Modifier.weight(1f))
            Action("Jump to file") { jumping = true }
          }
          if (review.truncated) TopNote("Some changes are missing from this comparison.")
        }
        entries.forEachIndexed { index, entry ->
          stickyHeader(key = "header$index", contentType = "file") { FileHeader(entry) }
          if (entry.folded) return@forEachIndexed
          val patch = entry.patch
          val error = entry.loaded as? Read.Failed
          when {
            error != null -> item("error$index", "error") { Notice(error.problem.words(), action = "Try again") { entry.loaded = null } }
            patch == null -> item("load$index", "load") {
              TopNote("Loading patch…")
              LaunchedEffect(entry) {
                snapshotFlow { list.layoutInfo.visibleItemsInfo.any { it.key == "load$index" } }.collectLatest { visible ->
                  if (visible && !entry.folded) cache.keep(entry, changes.patch(review, entry.repo, entry.file))
                }
              }
            }
            patch.omission != null -> item("omitted$index", "omitted") { TopNote(checkNotNull(patch.omission).words()) }
            else -> patch.hunks.forEachIndexed { h, hunk ->
              item("$index/$h", "hunk") { HunkHeader(hunk.header) }
              items(hunk.lines.size, key = { "$index/$h/$it" }, contentType = { "line" }) { row ->
                CodeLine(painter, entry, patch, hunk, hunk.lines[row], selection) { side, number ->
                  selection = selection.tapped(entry, patch, hunk, side, number)
                }
              }
            }
          }
        }
      }
      selection?.let { chosen ->
        key(chosen) { QuoteBar(changes, review, chosen, { selection = null }, append) }
      }
    }
    if (jumping) Picker("Jump to file", entries.size, { i -> entries[i].let { "${it.repo.name} · ${it.file.label()}" } }, { jumping = false }) { i ->
      jumping = false
      entries[i].folded = false
      scope.launch { list.scrollToItem(1 + entries.take(i).sumOf { it.count }) }
    }
  }
}

@Composable
@NonRestartableComposable
internal fun HunkHeader(text: String) {
  Txt(text, Fast.type.captionMono.copy(letterSpacing = 0.sp), Fast.colors.foregroundMuted,
    Modifier.fillMaxWidth().background(Fast.colors.groupedCard).padding(horizontal = 16.dp, vertical = 8.dp))
}

@Composable
internal fun FileHeader(entry: Entry) {
  val colors = Fast.colors
  val info = entry.file.info
  val patch = entry.patch
  if (patch != null && !entry.folded) LaunchedEffect(patch) {
    if (entry.wordDiffsPatch !== patch && entry.wordDiffsStarted !== patch) {
      entry.wordDiffsStarted = patch
      try {
        val computed = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Default) { computeWordDiffs(patch) }
        if (entry.wordDiffsStarted === patch) {
          entry.wordDiffs = computed
          entry.wordDiffsPatch = patch
        }
      } finally {
        if (entry.wordDiffsPatch !== patch && entry.wordDiffsStarted === patch) entry.wordDiffsStarted = null
      }
    }
    if (entry.colors.coveredTo < patch.source.text.length) kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Default) {
      SourceColors.scan(info.path, patch.source.text) { entry.colors = it }
    }
  }
  Row(Modifier.fillMaxWidth().background(colors.screen).heightIn(min = 58.dp).padding(horizontal = 8.dp),
    verticalAlignment = Alignment.CenterVertically) {
    Row(Modifier.weight(1f).clip(Fast.radius.cardShape).fastClickable(Press.Row) { entry.folded = !entry.folded }
      .heightIn(min = 48.dp), Arrangement.spacedBy(6.dp), Alignment.CenterVertically) {
      Icon(if (entry.folded) Glyphs.ChevronRight else Glyphs.ChevronDown, colors.foreground, 21.dp,
        Modifier.semantics { contentDescription = if (entry.folded) "Expand file" else "Fold file" })
      Column(Modifier.weight(1f)) {
        Txt(if (info.previousPath == null) entry.file.label().substringAfterLast('/') else entry.file.label(),
          Fast.type.footnoteMedium.copy(fontSize = 15.sp), colors.foreground, maxLines = 2)
        Txt(info.path.substringBeforeLast('/', entry.repo.name), Fast.type.label, colors.foregroundMuted, maxLines = 1)
      }
      ChangeCounts(info.additions, info.deletions)
    }
    Box(Modifier.size(44.dp).clip(CircleShape).semantics { contentDescription = "Viewed"; selected = entry.viewed }
      .fastClickable(Press.Circle) { entry.viewed = !entry.viewed }, contentAlignment = Alignment.Center) {
      Icon(if (entry.viewed) Glyphs.CheckCircle else Glyphs.Circle, if (entry.viewed) colors.statusDone else colors.iconMuted, 23.dp)
    }
  }
}

@Composable
@NonRestartableComposable
internal fun Action(text: String, enabled: Boolean = true, press: () -> Unit) {
  Box(Modifier.clip(CircleShape).fastClickable(Press.Row, enabled, press).heightIn(min = Fast.size.touch).padding(horizontal = Fast.space.unit * 2), contentAlignment = Alignment.Center) {
    Txt(text, Fast.type.footnoteMedium, if (enabled) Fast.colors.primaryText else Fast.colors.foregroundMuted, maxLines = 1)
  }
}
