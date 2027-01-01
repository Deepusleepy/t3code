package dev.deepu.fast.app.files

import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.WindowInsetsSides
import dev.deepu.fast.app.glass.Backdrop
import dev.deepu.fast.app.glass.LocalGlassBackdrop
import dev.deepu.fast.app.glass.rememberGlassBackdrop
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.asPaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.input.KeyboardActionHandler
import androidx.compose.foundation.text.input.TextFieldLineLimits
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.foundation.text.input.clearText
import androidx.compose.foundation.text.input.rememberTextFieldState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.input.pointer.AwaitPointerEventScope
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.PointerInputChange
import androidx.compose.ui.input.pointer.isOutOfBounds
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import dev.deepu.fast.app.nav.Route
import dev.deepu.fast.app.theme.Fast
import dev.deepu.fast.app.theme.Glyph
import dev.deepu.fast.app.theme.Glyphs
import dev.deepu.fast.app.theme.Icon
import androidx.activity.compose.BackHandler
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.draw.clip
import androidx.compose.ui.unit.sp
import dev.deepu.fast.app.review.*
import dev.deepu.fast.app.design.FastMotion
import dev.deepu.fast.app.design.FastPressFeedback as Press
import dev.deepu.fast.app.design.fastClickable
import dev.deepu.fast.app.glass.GlassStyle
import dev.deepu.fast.app.glass.glassSurface
import dev.deepu.fast.app.ui.IconButton
import dev.deepu.fast.app.ui.Txt
import dev.deepu.fast.app.ui.WARM_AFTER_MS
import dev.deepu.fast.app.ui.tap
import dev.deepu.fast.core.files.FileEntry
import dev.deepu.fast.core.files.SearchModel
import dev.deepu.fast.core.files.ThreadFolder
import dev.deepu.fast.core.files.TreeRow
import dev.deepu.fast.core.files.WorkspaceFiles
import dev.deepu.fast.core.files.treeRows
import dev.deepu.fast.core.files.unreadProblem
import dev.deepu.fast.core.runtime.T3Core

private val INDENT = 18.dp
private val KotlinFile = Glyph("M3 3h18l-9 9 9 9H3z", filled = true)

/** One workspace's files as a tree, and by name once something is typed. */
@Composable
internal fun FilesScreen(core: T3Core, route: Route.Files, onOpen: (String) -> Unit, onThread: () -> Unit, onMoved: (ThreadFolder) -> Unit, onBack: () -> Unit) {
  val files = rememberFiles(core, route.workspace)
  val open = remember(route.workspace) { OpenFolders.of(route.workspace) }
  val query = rememberTextFieldState()
  val refresh = {
    files.read("")
    open.value.forEach(files::read)
  }
  LaunchedEffect(files) { refresh() }
  var searching by rememberSaveable { mutableStateOf(false) }
  val tree = rememberLazyListState()
  val results = rememberLazyListState()
  fun cancel() {
    searching = false
    query.clearText()
  }
  BackHandler(searching) { cancel() }
  val source = LocalGlassBackdrop.current ?: rememberGlassBackdrop()
  Box(Modifier.fillMaxSize().background(Fast.colors.screen)) {
    Backdrop(source, background = Fast.colors.screen) {
      Column(Modifier.fillMaxSize().imePadding()) {
      val found by remember(files) { files.search(snapshotFlow { query.text.toString() }) }.collectAsState(SearchModel.EMPTY)
      Box(Modifier.weight(1f).fillMaxWidth()) {
        if (query.text.isBlank()) {
          Tree(files, tree, open.value, onToggle = open::toggle, onOpen)
        } else {
          Found(files, results, found, onOpen) { folder ->
            open.value += generateSequence(folder) { it.substringBeforeLast('/', "").ifEmpty { null } }
            refresh()
            cancel()
          }
        }
      }
      ThreadLines(core, route.workspace, onThread, onMoved)
      }
    }
    CompositionLocalProvider(LocalGlassBackdrop provides source) {
      FilesHeader(remember(route) { listOfNotNull(route.project, route.branch).joinToString(" · ") },
        query, searching, { searching = true }, ::cancel, refresh, onBack)
    }
  }
}

@Composable
internal fun FilesHeader(subtitle: String, query: TextFieldState, searching: Boolean, search: () -> Unit,
  cancel: () -> Unit, refresh: () -> Unit, back: () -> Unit,
) {
  val reveal by animateFloatAsState(if (searching) 1f else 0f, FastMotion.spec(FastMotion.CONTROL), label = "File search")
  if (!searching && reveal == 0f) {
    ToolHeader("Files", subtitle, back, actionCount = 2) {
      ToolButton(Glyphs.Refresh, "Refresh", refresh)
      ToolButton(Glyphs.Search, "Search files", search)
    }
  } else {
    ToolBand(Modifier.fillMaxWidth().windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Top)).height(56.dp).padding(horizontal = 12.dp)) { band ->
      Row(Modifier.fillMaxSize().then(band), Arrangement.spacedBy(8.dp, Alignment.End), Alignment.CenterVertically) {
        Box(Modifier.weight(1f), contentAlignment = Alignment.CenterEnd) {
          LineField(query, "Search files", Modifier.fillMaxWidth(.18f + .82f * reveal), Glyphs.Search, takesFocus = searching, glass = true)
        }
        ToolButton(Glyphs.Close, "Cancel search", cancel)
      }
    }
  }
}

@Composable
private fun Tree(files: WorkspaceFiles, list: LazyListState, open: Set<String>, onToggle: (String) -> Unit, onOpen: (String) -> Unit) {
  val folders by files.folders.collectAsState()
  val rows = remember(folders, open) { treeRows(folders, open) }
  val unread = remember(folders, open) { unreadProblem(folders, open) }
  Column(Modifier.fillMaxSize()) {
    if (unread != null) TopNote("${unread.words(folder = true)} These are the files as they were last seen.")
    LazyColumn(Modifier.weight(1f).fillMaxWidth(), list, contentPadding = listPadding()) {
      items(rows.size, key = { rows[it].key }, contentType = { rows[it] is TreeRow.Entry }) { index ->
        when (val row = rows[index]) {
          is TreeRow.Note -> TreeNote(row) { files.read(row.folder) }
          is TreeRow.Entry -> {
            val path = row.entry.path
            var isReadByFinger by remember(path) { mutableStateOf(false) }
            EntryRow(
              row.entry,
              depth = row.depth,
              first = index == 0, last = index == rows.lastIndex,
              isOpen = row.isOpen,
              onRest = {
                if (!row.entry.isFolder) files.warm(path)
                else if (path !in files.folders.value) {
                  files.read(path)
                  isReadByFinger = true
                }
              },
              onCancel = { if (row.entry.isFolder) isReadByFinger = false else files.cool(path) },
              onTap = {
                if (row.entry.isFolder) {
                  if (!row.isOpen && !isReadByFinger) files.read(path)
                  isReadByFinger = false
                  onToggle(path)
                } else {
                  onOpen(path)
                }
              },
            )
          }
        }
      }
    }
  }
}

@Composable
private fun TreeNote(row: TreeRow.Note, onRetry: () -> Unit) {
  val problem = row.problem
  val words =
    when {
      row.reading -> "Loading…"
      problem != null -> "${problem.words(folder = true)} Tap to try again."
      else -> "Nothing in here."
    }
  Txt(
    words, Fast.type.footnote, Fast.colors.foregroundMuted,
    Modifier.fillMaxWidth().tap(enabled = problem != null && !row.reading, onClick = onRetry).padding(start = Fast.space.gutter + INDENT * (row.depth + 1), end = Fast.space.gutter, top = 10.dp, bottom = 10.dp),
  )
}

@Composable
private fun Found(files: WorkspaceFiles, list: LazyListState, found: SearchModel, onOpen: (String) -> Unit, onOpenFolder: (String) -> Unit) {
  val problem = found.problem
  if (found.entries.isEmpty()) {
    if (problem != null) Notice(problem.words(folder = true)) else if (!found.searching) Notice("No file has a name like that.")
    return
  }
  LazyColumn(Modifier.fillMaxSize(), state = list, contentPadding = listPadding()) {
    items(found.entries.size, key = { found.entries[it].path }, contentType = { "result" }) { index ->
      val entry = found.entries[index]
      EntryRow(
        entry,
        depth = null, first = index == 0, last = index == found.entries.lastIndex,
        isOpen = false,
        onRest = { if (!entry.isFolder) files.warm(entry.path) },
        onCancel = { if (!entry.isFolder) files.cool(entry.path) },
        onTap = { if (entry.isFolder) onOpenFolder(entry.path) else onOpen(entry.path) },
      )
    }
    if (found.truncated && !found.searching) {
      item(key = "/more", contentType = "more") { Txt("Only the closest ${found.entries.size} are here. Type more to narrow it.", Fast.type.footnote, Fast.colors.foregroundMuted, Modifier.padding(Fast.space.gutter)) }
    }
  }
}

/** One file or folder. With no [depth] it stands outside a tree and names the folder it is in. */
@Composable
internal fun EntryRow(entry: FileEntry, depth: Int?, first: Boolean, last: Boolean, isOpen: Boolean, onRest: () -> Unit, onCancel: () -> Unit, onTap: () -> Unit) {
  val theme = Fast.theme
  val colors = theme.colors
  val rested by rememberUpdatedState(onRest)
  val cancelled by rememberUpdatedState(onCancel)
  Row(
    Modifier
      .fillMaxWidth()
      .groupRow(first, last, 46.dp + INDENT * (depth ?: 0))
      .pointerInput(entry.path) { awaitEachGesture { awaitRest({ rested() }, { cancelled() }) } }
      .fastClickable(Press.Row, onClick = onTap)
      .semantics { if (entry.isFolder) contentDescription = if (isOpen) "${entry.name}, open folder" else "${entry.name}, folder" }
      .heightIn(min = 46.dp)
      .padding(start = 6.dp + INDENT * (depth ?: 0).coerceAtMost(7), end = theme.space.gutter),
    verticalAlignment = Alignment.CenterVertically,
    horizontalArrangement = Arrangement.spacedBy(6.dp),
  ) {
    if (depth != null) {
      if (entry.isFolder) Icon(if (isOpen) Glyphs.ChevronDown else Glyphs.ChevronRight, colors.iconMuted, 14.dp) else Spacer(Modifier.width(14.dp))
    }
    val glyph = when {
      entry.isFolder -> Glyphs.Folder
      entry.name.endsWith(".kt") -> KotlinFile
      else -> FileGlyphs.File
    }
    Icon(glyph, colors.iconMuted, 17.dp)
    Column(Modifier.weight(1f)) {
      Txt(entry.name, theme.type.body.copy(fontSize = 15.sp), if (entry.ignored) colors.foregroundTertiary else colors.foreground, maxLines = 1)
      if (depth == null && '/' in entry.path) Txt(entry.path.substringBeforeLast('/'), theme.type.label, colors.foregroundMuted, maxLines = 1)
    }
  }
}

/**
 * Tells a finger that rests on a row from one that begins to scroll the list, so only the first starts a read. [onCancel]
 * follows [onRest] when the finger then leaves without a tap.
 */
private suspend fun AwaitPointerEventScope.awaitRest(onRest: () -> Unit, onCancel: () -> Unit) {
  val down = awaitFirstDown(pass = PointerEventPass.Initial)
  if (withTimeoutOrNull(WARM_AFTER_MS) { awaitTap(down, within = viewConfiguration.touchSlop / 4) } != null) return
  onRest()
  if (!awaitTap(down, within = Float.POSITIVE_INFINITY)) onCancel()
}

/** Whether [down] lifts as a tap, having stayed [within] that distance and never been taken by a scroll. */
private suspend fun AwaitPointerEventScope.awaitTap(down: PointerInputChange, within: Float): Boolean {
  while (true) {
    val change = awaitPointerEvent(PointerEventPass.Final).changes.firstOrNull { it.id == down.id } ?: return false
    if (change.isOutOfBounds(size, extendedTouchPadding)) return false
    if (!change.pressed) return true
    if (change.previousPressed && change.isConsumed || (change.position - down.position).getDistance() > within) return false
  }
}

@Composable
private fun listPadding(): PaddingValues = PaddingValues(start = 10.dp, end = 10.dp, top = WindowInsets.safeDrawing.asPaddingValues().calculateTopPadding() + 70.dp, bottom = WindowInsets.navigationBars.asPaddingValues().calculateBottomPadding() + Fast.space.gutter)

/** A one-line field with room for [trailing] at its end, or a way to clear it. */
@Composable
internal fun LineField(
  state: TextFieldState,
  hint: String,
  modifier: Modifier = Modifier,
  glyph: Glyph? = null,
  keyboard: KeyboardType = KeyboardType.Text,
  action: ImeAction = ImeAction.Search,
  takesFocus: Boolean = false,
  onDone: (() -> Unit)? = null,
  glass: Boolean = false,
  trailing: (@Composable () -> Unit)? = null,
) {
  val theme = Fast.theme
  val colors = theme.colors
  val isEmpty by remember(state) { derivedStateOf { state.text.isEmpty() } }
  val focus = remember { FocusRequester() }
  if (takesFocus) LaunchedEffect(focus) { focus.requestFocus() }
  Row(
    modifier
      .fillMaxWidth()
      .then(if (glass) Modifier.glassSurface(GlassStyle.Control, 23.dp, colors.control, stretch = true)
        else Modifier.background(colors.composerSurface, theme.radius.fieldShape)
          .border(theme.size.hairline, colors.composerBorder, theme.radius.fieldShape))
      .heightIn(min = 46.dp)
      .padding(start = theme.space.unit * 3),
    verticalAlignment = Alignment.CenterVertically,
    horizontalArrangement = Arrangement.spacedBy(theme.space.unit * 2),
  ) {
    if (glyph != null) Icon(glyph, colors.iconMuted, theme.size.iconSmall)
    Box(Modifier.weight(1f)) {
      if (isEmpty) Txt(hint, theme.type.body, colors.placeholder, maxLines = 1)
      BasicTextField(
        state,
        Modifier.fillMaxWidth().focusRequester(focus).semantics { contentDescription = hint },
        textStyle = theme.composerTextStyle,
        cursorBrush = theme.cursorBrush,
        lineLimits = TextFieldLineLimits.SingleLine,
        keyboardOptions = KeyboardOptions(autoCorrectEnabled = false, keyboardType = keyboard, imeAction = action),
        onKeyboardAction = KeyboardActionHandler { default -> onDone?.invoke() ?: default() },
      )
    }
    if (trailing != null) trailing()
    else if (!isEmpty) IconButton(Glyphs.Close, "Clear", onClick = { state.clearText() }, tint = colors.iconMuted, iconSize = theme.size.iconSmall)
  }
}
