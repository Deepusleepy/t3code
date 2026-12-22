package dev.deepu.fast.app.files

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.asPaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.ime
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.union
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.foundation.text.input.rememberTextFieldState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import dev.deepu.fast.app.images.ImageViewer
import dev.deepu.fast.app.images.LocalPictures
import dev.deepu.fast.app.nav.Route
import dev.deepu.fast.app.theme.Fast
import dev.deepu.fast.app.theme.Glyphs
import dev.deepu.fast.app.ui.AppBar
import dev.deepu.fast.app.ui.IconButton
import dev.deepu.fast.app.ui.Txt
import dev.deepu.fast.app.ui.copyToClipboard
import dev.deepu.fast.app.ui.shareText
import dev.deepu.fast.app.ui.tap
import dev.deepu.fast.core.ThreadRef
import dev.deepu.fast.core.files.FileContent
import dev.deepu.fast.core.files.FileLinks
import dev.deepu.fast.core.files.FileView
import dev.deepu.fast.core.files.Matches
import dev.deepu.fast.core.files.SourceColors
import dev.deepu.fast.core.files.SourceRows
import dev.deepu.fast.core.files.findIn
import dev.deepu.fast.core.files.quoteOf
import dev.deepu.fast.core.runtime.T3Core
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private const val NOWHERE = 0
private const val SLOW_MS = 200L

/** Whether long lines wrap, for every file opened while the app runs. */
private var wrapsLines by mutableStateOf(false)

/** What a file screen asks of the text it shows. The text answers once it is there. */
private class TextTools {
  var layout by mutableStateOf<SourceLayout?>(null)
  var isFinding by mutableStateOf(false)

  fun stopFinding() {
    isFinding = false
    layout?.marks?.apply {
      matches = Matches.NONE
      match = NEVER
    }
  }
}

/** One file, read only: text with its lines and colors, or an image. */
@Composable
internal fun FileScreen(core: T3Core, route: Route.File, onThread: () -> Unit, onBack: () -> Unit) {
  val workspace = route.workspace
  val files = rememberFiles(core, workspace)
  var asked by remember { mutableIntStateOf(0) }
  val view by remember(files, asked) { files.open(route.path) }.collectAsState(NOT_YET)
  val content = view.content
  val context = LocalContext.current
  val scope = rememberCoroutineScope()
  val tools = remember { TextTools() }
  var isMenuOpen by remember { mutableStateOf(false) }
  val find = rememberTextFieldState()
  var line by rememberSaveable { mutableIntStateOf(route.line ?: NOWHERE) }
  var lineEnd by rememberSaveable { mutableIntStateOf(route.endLine ?: NOWHERE) }
  val name = route.path.substringAfterLast('/')
  val thread = remember(workspace) { ThreadRef(workspace.environment, workspace.thread) }
  val share: (String) -> Unit = { text -> scope.launch(Dispatchers.Main.immediate) { shareText(context, text, name) } }
  Box(Modifier.fillMaxSize()) {
    Column(Modifier.fillMaxSize().background(Fast.colors.header)) {
      AppBar(title = name, subtitle = remember(route) { listOfNotNull(route.project, route.path.substringBeforeLast('/', "").ifEmpty { null }).joinToString(" · ") }, onBack = onBack) {
        if (content is FileContent.Text) IconButton(Glyphs.Search, "Find", onClick = { if (tools.isFinding) tools.stopFinding() else tools.isFinding = true })
        IconButton(FileGlyphs.More, "More", onClick = { isMenuOpen = true })
      }
      if (content is FileContent.Text && tools.isFinding) FindBar(find, tools)
      Column(Modifier.weight(1f).fillMaxWidth().background(Fast.colors.screen).imePadding()) {
        for (note in notesOn(view)) Txt(note, Fast.type.footnote, Fast.colors.foregroundMuted, Modifier.fillMaxWidth().background(Fast.colors.header).padding(horizontal = Fast.space.gutter, vertical = Fast.space.unit * 2))
        Box(Modifier.weight(1f).fillMaxWidth()) {
          when (content) {
            is FileContent.Text ->
              if (content.source.text.isEmpty()) Notice("This file is empty.")
              else TextFile(content, route.path, tools, line, lineEnd, onArrived = { line = NOWHERE }, Modifier.fillMaxSize())
            is FileContent.Picture -> PictureFile(content, name, Modifier.fillMaxSize())
            null -> {
              val problem = view.problem
              if (problem != null) Notice(problem.words(), action = "Try again") { asked++ } else SlowNotice()
            }
          }
        }
        Foot(core, thread, route.path, tools.takeIf { content is FileContent.Text }, share, onThread)
      }
    }
    if (isMenuOpen) {
      FileMenu(
        text = content as? FileContent.Text,
        path = FileLinks.absolute(workspace.root, route.path),
        onLine = { chosen ->
          lineEnd = NOWHERE
          line = chosen
        },
        onRead = { asked++ },
        onCopy = { copyToClipboard(context, it) },
        onShare = share,
        onClose = { isMenuOpen = false },
      )
    }
  }
}

private val NOT_YET = FileView(null, reading = true, problem = null)

private fun notesOn(view: FileView): List<String> {
  val content = view.content ?: return emptyList()
  val problem = view.problem
  val text = content as? FileContent.Text
  return listOfNotNull(
    if (content.outside) "This file is outside this thread's workspace." else null,
    when {
      problem != null -> "${problem.words()} This is how the file was last seen."
      text?.partial != true -> null
      view.reading -> "Showing the beginning while the rest loads."
      else -> "Only the first ${byteWords(text.source.text.length.toLong())} of ${byteWords(text.byteLength)} are here."
    },
  )
}

@Composable
private fun SlowNotice() {
  val isSlow by produceState(false) {
    delay(SLOW_MS)
    value = true
  }
  if (isSlow) Notice("Loading…")
}

@Composable
private fun TextFile(content: FileContent.Text, path: String, tools: TextTools, line: Int, lineEnd: Int, onArrived: () -> Unit, modifier: Modifier) {
  val theme = Fast.theme
  val density = LocalDensity.current
  val painter = remember(theme, density) { SourcePainter(theme, density) }
  BoxWithConstraints(modifier.fillMaxWidth()) {
    val source = content.source
    val height = constraints.maxHeight
    val list = rememberSaveable(saver = LazyListState.Saver) {
      val (page, offset) = if (line == NOWHERE || wrapsLines) 0 to 0 else SourceLayout.placeOf(minOf(line, source.lineCount) - 1, painter, height)
      LazyListState(page, offset)
    }
    val columns = if (wrapsLines) SourceLayout.columnsIn(constraints.maxWidth, source, painter, density) else null
    val marks = remember(source) { Marks(source) }
    var pointed by remember { mutableStateOf<IntRange?>(if (line == NOWHERE) null else line - 1..maxOf(line, lineEnd) - 1) }
    val made = remember(marks, painter, columns) { if (columns == null) SourceLayout(marks, SourceRows.unwrapped(source), painter, density, list) else null }
    var layout by remember { mutableStateOf(made) }
    LaunchedEffect(marks, painter, columns) {
      val before = layout
      if (before != null && before === made) return@LaunchedEffect
      val next = made ?: SourceLayout(marks, withContext(Dispatchers.Default) { SourceRows.wrapped(source, columns!!) }, painter, density, list)
      if (before != null && before.rows.columns != columns) {
        val topLine = before.rows.line(before.topRow)
        val (page, offset) = SourceLayout.placeOf(next.rows.row(minOf(topLine, source.lineCount - 1)), painter, height = 0)
        list.requestScrollToItem(page, offset)
      }
      next.width = before?.width ?: 0
      next.height = before?.height ?: height
      next.slide(before?.sideways ?: 0f)
      layout = next
    }
    LaunchedEffect(marks) { withContext(Dispatchers.Default) { SourceColors.scan(path, source.text) { marks.colors = it } } }
    val shown = layout ?: return@BoxWithConstraints
    LaunchedEffect(shown) { tools.layout = shown }
    LaunchedEffect(shown, line, content.partial) {
      if (line == NOWHERE || (line > shown.rows.source.lineCount && content.partial)) return@LaunchedEffect
      val target = minOf(line, shown.rows.source.lineCount) - 1
      pointed = target..maxOf(target, minOf(lineEnd, shown.rows.source.lineCount) - 1)
      shown.slide(-shown.sideways)
      shown.show(shown.rows.row(target))
      onArrived()
    }
    val bottom = WindowInsets.navigationBars.asPaddingValues().calculateBottomPadding() + theme.space.gutter
    SourceView(shown, list, pointed, bottom, onTouched = { pointed = null }, Modifier.fillMaxSize())
  }
}

@Composable
private fun FindBar(field: TextFieldState, tools: TextTools) {
  val layout = tools.layout
  val marks = layout?.marks
  var searched by remember { mutableStateOf<Marks?>(null) }
  LaunchedEffect(marks) {
    if (marks == null) return@LaunchedEffect
    snapshotFlow { field.text.toString() }.collectLatest { query ->
      val found = withContext(Dispatchers.Default) { findIn(marks.source.text, query) }
      marks.matches = found
      searched = marks
      marks.match = NEVER
      val now = tools.layout ?: return@collectLatest
      if (found.count > 0) stand(now, found.firstFrom(now.rows.start(now.topRow)) % found.count)
    }
  }
  BackHandler(onBack = tools::stopFinding)
  val matches = marks?.matches ?: Matches.NONE
  fun step(by: Int) {
    if (layout != null && matches.count > 0) stand(layout, (layout.marks.match + by + matches.count) % matches.count)
  }
  LineField(field, "Find in file", Modifier.padding(horizontal = Fast.space.gutter).padding(bottom = Fast.space.unit * 2), takesFocus = true, onDone = { step(1) }) {
    Row(verticalAlignment = Alignment.CenterVertically) {
      val words =
        when {
          field.text.isEmpty() || searched !== marks || matches.query != field.text.toString() -> ""
          matches.count == 0 -> "None"
          else -> "${marks!!.match + 1}/${matches.count}${if (matches.more) "+" else ""}"
        }
      Txt(words, Fast.type.labelTnum, Fast.colors.foregroundMuted, maxLines = 1)
      IconButton(Glyphs.ChevronUp, "Previous match", onClick = { step(-1) }, enabled = matches.count > 0)
      IconButton(Glyphs.ChevronDown, "Next match", onClick = { step(1) }, enabled = matches.count > 0)
    }
  }
}

private fun stand(layout: SourceLayout, match: Int) {
  val marks = layout.marks
  marks.match = match
  layout.reveal(marks.matches.start(match), marks.matches.end(match))
}

@Composable
private fun Foot(core: T3Core, thread: ThreadRef, path: String, tools: TextTools?, onShare: (String) -> Unit, onThread: () -> Unit) {
  WaitingLine(core, thread, onThread, isLowest = tools?.layout?.marks?.selected == null)
  if (tools != null) SelectionBar(core, thread, path, tools, onShare)
}

@Composable
private fun SelectionBar(core: T3Core, thread: ThreadRef, path: String, tools: TextTools, onShare: (String) -> Unit) {
  val marks = tools.layout?.marks ?: return
  val selected = marks.selected ?: return
  val context = LocalContext.current
  val theme = Fast.theme
  val lines = remember(selected) { selected.lines(marks.source) }
  val clear = { marks.selected = null }
  BackHandler(onBack = clear)
  Row(
    Modifier.fillMaxWidth().background(theme.colors.header).windowInsetsPadding(WindowInsets.navigationBars).padding(start = theme.space.gutter, end = theme.space.unit),
    verticalAlignment = Alignment.CenterVertically,
  ) {
    Txt(if (lines.first == lines.last) "Line ${lines.first + 1}" else "Lines ${lines.first + 1}–${lines.last + 1}", theme.type.footnote, theme.colors.foregroundMuted, Modifier.weight(1f), maxLines = 1)
    BarWord("Copy") {
      copyToClipboard(context, selected.text(marks.source))
      clear()
    }
    BarWord("Share") { onShare(selected.text(marks.source)) }
    BarWord("Quote") {
      val quote = quoteOf(path, marks.source, lines.first, lines.last)
      if (quote == null) return@BarWord tell(context, "That is too long for one message. Select fewer lines.")
      if (!core.addToDraft(thread, quote)) return@BarWord tell(context, "This host is no longer paired.")
      tell(context, "Quoted in your message")
      clear()
    }
    IconButton(Glyphs.Close, "Clear selection", onClick = clear, tint = theme.colors.iconMuted, iconSize = theme.size.iconComposer)
  }
}

@Composable
private fun BarWord(label: String, onClick: () -> Unit) {
  Box(Modifier.tap(onClick = onClick).heightIn(min = Fast.size.touch).padding(horizontal = Fast.space.unit * 3), contentAlignment = Alignment.Center) {
    Txt(label, Fast.type.footnoteMedium, Fast.colors.primaryText, maxLines = 1)
  }
}

@Composable
private fun PictureFile(content: FileContent.Picture, name: String, modifier: Modifier) {
  val pictures = LocalPictures.current
  var isWhole by rememberSaveable { mutableStateOf(false) }
  BoxWithConstraints(modifier.fillMaxWidth(), contentAlignment = Alignment.Center) {
    val edge = maxOf(constraints.maxWidth, constraints.maxHeight)
    var isUnreadable by remember(content.file) { mutableStateOf(false) }
    val bitmap by
      produceState<ImageBitmap?>(null, content.file, pictures) {
        val decoded = pictures?.full(content.file, edge)
        if (decoded != null) value = decoded else isUnreadable = true
      }
    bitmap?.let { Image(it, null, Modifier.fillMaxSize().tap { isWhole = true }.semantics { contentDescription = name }, contentScale = ContentScale.Inside) }
    if (isUnreadable) Notice("This image cannot be shown here.")
  }
  if (isWhole) ImageViewer({ content.file }, onClose = { isWhole = false })
}

@Composable
private fun FileMenu(text: FileContent.Text?, path: String, onLine: (Int) -> Unit, onRead: () -> Unit, onCopy: (String) -> Unit, onShare: (String) -> Unit, onClose: () -> Unit) {
  val theme = Fast.theme
  val colors = theme.colors
  var isChoosingLine by remember { mutableStateOf(false) }
  BackHandler(onBack = onClose)
  Box(Modifier.fillMaxSize().background(colors.floatingFill.copy(alpha = 0.6f)).tap(onClick = onClose), contentAlignment = Alignment.BottomCenter) {
    Column(
      Modifier
        .widthIn(max = theme.size.readableMaxWidth)
        .fillMaxWidth()
        .tap {}
        .background(colors.card, theme.radius.cardShape)
        .border(theme.size.hairline, colors.border, theme.radius.cardShape)
        .windowInsetsPadding(WindowInsets.ime.union(WindowInsets.navigationBars))
        .padding(theme.space.cardPad),
      verticalArrangement = Arrangement.spacedBy(theme.space.unit),
    ) {
      @Composable
      fun item(label: String, onPick: () -> Unit) =
        Txt(label, theme.type.body, colors.foreground, Modifier.fillMaxWidth().tap { onPick(); onClose() }.heightIn(min = theme.size.touch).padding(vertical = theme.space.unit * 3), maxLines = 1)
      if (isChoosingLine && text != null) {
        val field = rememberTextFieldState()
        val go = {
          field.text.toString().toIntOrNull()?.takeIf { it > 0 }?.let(onLine)
          onClose()
        }
        LineField(field, "Line, up to ${text.source.lineCount}", keyboard = KeyboardType.Number, action = ImeAction.Go, takesFocus = true, onDone = go) { BarWord("Go", go) }
        return@Column
      }
      if (text != null) {
        Txt("Go to line", theme.type.body, colors.foreground, Modifier.fillMaxWidth().tap { isChoosingLine = true }.heightIn(min = theme.size.touch).padding(vertical = theme.space.unit * 3))
        item(if (wrapsLines) "Stop wrapping long lines" else "Wrap long lines") { wrapsLines = !wrapsLines }
      }
      item("Copy path") { onCopy(path) }
      if (text != null) {
        item("Copy file") { onCopy(text.source.text) }
        item("Share file") { onShare(text.source.text) }
      }
      item("Load again", onRead)
    }
  }
}
