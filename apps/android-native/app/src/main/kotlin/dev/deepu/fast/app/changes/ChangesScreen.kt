package dev.deepu.fast.app.changes

import android.content.ComponentCallbacks2
import android.content.res.Configuration
import androidx.activity.compose.BackHandler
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
    val visible = visibleTools(core, workspace.ref)
    val tools = visible.tools
    val retry = { refresh += 1 }
    BackHandler(onBack = onBack)
    Column(Modifier.fillMaxSize().background(Fast.colors.screen).navigationBarsPadding().imePadding()) {
      AppBar("Changes", visible.host, onBack) {
        IconButton(Glyphs.Refresh, "Refresh changes", retry)
      }
      val usable = tools != null && tools.workspace(workspace.thread) == workspace
      key(tools, usable, scope, refresh) {
        var trimmed by remember { mutableStateOf(false) }
        if (usable) OnMemoryPressure { trimmed = true }
        val changes = remember { if (tools != null && usable) Changes(tools, workspace) else null }
        if (trimmed) Notice("Changes were cleared to free memory.", action = "Reload", onAction = retry)
        else if (changes == null || tools == null) Notice((if (tools == null) Problem.Offline else Problem.Stale).words(), action = "Try again", onAction = retry)
        else ScopeView(changes, scope, { scope = it }, retry) { quote ->
          if (tools.workspace(workspace.thread) == workspace && core.addToDraft(workspace.ref, quote)) {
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
        if (level >= ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW) clear()
      }
    }
    app.registerComponentCallbacks(callbacks)
    onDispose { app.unregisterComponentCallbacks(callbacks) }
  }
}

@Composable
@OptIn(ExperimentalLayoutApi::class)
private fun ScopeView(changes: Changes, scope: ChangeScope, select: (ChangeScope) -> Unit, retry: () -> Unit, append: (String) -> Boolean) {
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
  FlowRow(Modifier.fillMaxWidth().padding(horizontal = Fast.space.gutter), horizontalArrangement = Arrangement.spacedBy(Fast.space.unit),
    verticalArrangement = Arrangement.spacedBy(Fast.space.unit)) {
    FastButton(selected?.let { "Turn $it ▾" } ?: "Turn", if (scope is ChangeScope.Turn) ButtonTone.Primary else ButtonTone.Secondary, {
      if (turns.isEmpty()) select(ChangeScope.Turn()) else chooseTurn = !chooseTurn
    })
    FastButton("Uncommitted", if (scope == ChangeScope.Uncommitted) ButtonTone.Primary else ButtonTone.Secondary, { select(ChangeScope.Uncommitted) })
    FastButton("Branch", if (scope == ChangeScope.Branch) ButtonTone.Primary else ButtonTone.Secondary, { select(ChangeScope.Branch) })
  }
  Box(Modifier.fillMaxSize()) {
    when (val read = result) {
      null -> Notice("Loading changes…")
      is Read.Failed -> Notice(read.problem.words(), action = "Try again", onAction = retry)
      is Read.Ready -> ReviewList(changes, read.value, append)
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
  BackHandler(onBack = close)
  Column(Modifier.fillMaxSize().background(Fast.colors.screen).modalBarrier().padding(horizontal = Fast.space.gutter)) {
    Row(verticalAlignment = Alignment.CenterVertically) {
      Txt(title, Fast.type.headlineBold, Fast.colors.foreground, Modifier.weight(1f))
      IconButton(Glyphs.Close, "Close", close)
    }
    LazyColumn {
      items(count) { i ->
        Txt(label(i), Fast.type.footnote, Fast.colors.foreground, Modifier.fillMaxWidth().tap { pick(i) }.heightIn(min = Fast.size.touch).padding(vertical = Fast.space.unit * 3))
      }
    }
  }
}

internal class Entry(val repo: Repository, val file: ChangeFile) {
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
    }
  }
}

@Composable
private fun ReviewList(changes: Changes, review: Review, append: (String) -> Boolean) {
  val entries = remember(review) { review.repositories.flatMap { repo -> repo.files.map { Entry(repo, it) } } }
  val list = rememberLazyListState()
  val cache = remember { PatchCache() }
  var jumping by remember { mutableStateOf(false) }
  var selection by remember { mutableStateOf<Selection?>(null) }
  val scope = rememberCoroutineScope()
  val theme = Fast.theme
  val painter = rememberPainter()
  if (entries.isEmpty()) {
    Notice(if (review.truncated) "The host returned an incomplete comparison." else "No changes")
    return
  }
  Box(Modifier.fillMaxSize()) {
    Column {
      Row(Modifier.fillMaxWidth().padding(horizontal = theme.space.gutter), verticalAlignment = Alignment.CenterVertically) {
        Txt(if (entries.size == 1) "1 file" else "${entries.size} files", theme.type.labelMedium, theme.colors.foregroundMuted, Modifier.weight(1f))
        Action("Jump to file") { jumping = true }
      }
      if (review.truncated) TopNote("Some changes are missing from this comparison.")
      LazyColumn(Modifier.weight(1f).fillMaxWidth(), state = list) {
        entries.forEachIndexed { index, entry ->
          stickyHeader(key = "header$index") { FileHeader(entry) }
          if (entry.folded) return@forEachIndexed
          val patch = entry.patch
          val error = entry.loaded as? Read.Failed
          when {
            error != null -> item("error$index") { Notice(error.problem.words(), action = "Try again") { entry.loaded = null } }
            patch == null -> item("load$index") {
              TopNote("Loading patch…")
              LaunchedEffect(entry) {
                snapshotFlow { list.layoutInfo.visibleItemsInfo.any { it.key == "load$index" } }.collectLatest { visible ->
                  if (visible && !entry.folded) cache.keep(entry, changes.patch(review, entry.repo, entry.file))
                }
              }
            }
            patch.omission != null -> item("omitted$index") { TopNote(checkNotNull(patch.omission).words()) }
            else -> patch.hunks.forEachIndexed { h, hunk ->
              item("$index/$h") { TopNote(hunk.header) }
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
      scope.launch { list.scrollToItem(entries.take(i).sumOf { it.count }) }
    }
  }
}

@Composable
private fun FileHeader(entry: Entry) {
  val theme = Fast.theme
  val info = entry.file.info
  Row(Modifier.fillMaxWidth().background(theme.colors.groupedCard).padding(horizontal = theme.space.unit * 2), verticalAlignment = Alignment.CenterVertically) {
    IconButton(if (entry.folded) Glyphs.ChevronRight else Glyphs.ChevronDown, if (entry.folded) "Expand file" else "Fold file", { entry.folded = !entry.folded })
    Column(Modifier.weight(1f).tap { entry.folded = !entry.folded }.padding(vertical = theme.space.unit * 2)) {
      Txt(entry.file.label(), theme.type.footnoteMedium, theme.colors.foreground, maxLines = 3)
      Txt("${entry.repo.name} · +${info.additions} −${info.deletions}", theme.type.labelTnum, theme.colors.foregroundMuted, maxLines = 2)
    }
    Action(if (entry.viewed) "✓ Viewed" else "Viewed") { entry.viewed = !entry.viewed }
  }
}

@Composable
internal fun Action(text: String, enabled: Boolean = true, press: () -> Unit) {
  Box(Modifier.tap(enabled, press).heightIn(min = Fast.size.touch).padding(horizontal = Fast.space.unit * 2), contentAlignment = Alignment.Center) {
    Txt(text, Fast.type.footnoteMedium, if (enabled) Fast.colors.primaryText else Fast.colors.foregroundMuted, maxLines = 1)
  }
}
