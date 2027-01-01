package dev.deepu.fast.app.files

import dev.deepu.fast.app.thread.LocalDraftTargets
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
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.foundation.text.input.rememberTextFieldState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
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
import dev.deepu.fast.app.review.ToolHeader
import dev.deepu.fast.app.review.ToolButton
import dev.deepu.fast.app.ui.IconButton
import dev.deepu.fast.app.ui.Txt
import dev.deepu.fast.app.ui.copyToClipboard
import dev.deepu.fast.app.ui.shareText
import dev.deepu.fast.app.ui.modalBarrier
import dev.deepu.fast.app.ui.tap
import dev.deepu.fast.core.files.DelimitedTable
import dev.deepu.fast.core.files.FileContent
import dev.deepu.fast.core.files.FileLinks
import dev.deepu.fast.core.files.FileView
import dev.deepu.fast.core.files.Matches
import dev.deepu.fast.core.files.SourceColors
import dev.deepu.fast.core.files.SourceRows
import dev.deepu.fast.core.files.ThreadFolder
import dev.deepu.fast.core.files.Workspace
import dev.deepu.fast.core.files.findIn
import dev.deepu.fast.core.files.quoteOf
import dev.deepu.fast.core.files.readDelimited
import dev.deepu.fast.core.runtime.T3Core
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.first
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

  /** The layout of [text], or null while the one held still shows what the file was before. */
  fun of(text: FileContent.Text?): SourceLayout? = layout?.takeIf { it.rows.source === text?.source }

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
internal fun FileScreen(core: T3Core, route: Route.File, onThread: () -> Unit, onMoved: (ThreadFolder) -> Unit, onBack: () -> Unit) {
  val workspace = route.workspace
  val files = rememberFiles(core, workspace)
  var asked by remember { mutableIntStateOf(0) }
  val view by remember(files, route.path, asked) { files.preview(route.path) }.collectAsState(NOT_YET)
  val content = view.content
  val text = (content as? FileContent.Text)?.takeIf { it.source.text.isNotEmpty() }
  val context = LocalContext.current
  val scope = rememberCoroutineScope()
  val tools = remember { TextTools() }
  var isMenuOpen by remember { mutableStateOf(false) }
  val find = rememberTextFieldState()
  var line by rememberSaveable { mutableIntStateOf(route.line ?: NOWHERE) }
  var lineEnd by rememberSaveable { mutableIntStateOf(route.endLine ?: NOWHERE) }
  val name = route.path.substringAfterLast('/')
  val actions = rememberFileActions(name, content)
  val delimiter = when (name.substringAfterLast('.', "").lowercase()) {
    "csv" -> ','
    "tsv" -> '\t'
    else -> null
  }
  var raw by rememberSaveable(route.path) { mutableStateOf(route.line != null) }
  val table = text != null && delimiter != null && !raw
  val layout = if (table) null else tools.of(text)
  val share: (String) -> Unit = { shared -> scope.launch(Dispatchers.Main.immediate) { shareText(context, shared, name) } }
  if (text == null) LaunchedEffect(tools) { tools.stopFinding() }
  Box(Modifier.fillMaxSize()) {
    Column(Modifier.fillMaxSize().background(Fast.colors.screen)) {
      ToolHeader(title = name, actionCount = if (text == null) 1 else 2, subtitle = remember(route) { listOfNotNull(route.project, route.path.substringBeforeLast('/', "").ifEmpty { null }).joinToString(" · ") }, onBack = onBack) {
        if (text != null) ToolButton(Glyphs.Search, "Find", onClick = {
          if (tools.isFinding) tools.stopFinding() else {
            raw = true
            tools.isFinding = true
          }
        })
        ToolButton(FileGlyphs.More, "More", onClick = { isMenuOpen = true })
      }
      if (text != null && delimiter != null) {
        TableModeBar(table) {
          if (raw) tools.stopFinding()
          raw = !raw
        }
      }
      if (text != null && tools.isFinding) FindBar(find, layout, tools::stopFinding)
      Column(Modifier.weight(1f).fillMaxWidth().background(Fast.colors.screen).imePadding()) {
        for (note in notesOn(view)) TopNote(note)
        Box(Modifier.weight(1f).fillMaxWidth()) {
          when (content) {
            is FileContent.Text ->
              if (content.source.text.isEmpty()) Notice("This file is empty.")
              else TextFile(content, view.reading, route.path, tools, line, lineEnd, onArrived = { line = NOWHERE }, Modifier.fillMaxSize(), if (table) delimiter else null)
            is FileContent.Document -> RichPreview(File(content.file), name)
            is FileContent.Picture -> PictureFile(content, name, Modifier.fillMaxSize())
            null -> {
              val problem = view.problem
              if (problem != null) Notice(problem.words(), action = "Try again") { asked++ } else SlowNotice()
            }
          }
        }
        ThreadLines(core, workspace, onThread, onMoved, isLowest = layout?.marks?.selected == null)
        if (layout != null) SelectionBar(core, workspace, route.path, layout.marks, share)
      }
    }
    if (isMenuOpen) {
      FileMenu(
        text = content as? FileContent.Text,
        path = FileLinks.absolute(workspace.root, route.path),
        onLine = { chosen ->
          raw = true
          lineEnd = NOWHERE
          line = chosen
        },
        onRead = { asked++ },
        onCopy = { copyToClipboard(context, it) },
        actions = actions.takeIf { content != null && content !is FileContent.Document && content.complete },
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
internal fun TableModeBar(table: Boolean, onToggle: () -> Unit) {
  Row(Modifier.fillMaxWidth().background(Fast.colors.subtle), Arrangement.SpaceBetween, Alignment.CenterVertically) {
    Txt(if (table) "Table preview" else "Raw text", Fast.type.labelMedium, Fast.colors.foreground, Modifier.padding(start = Fast.space.gutter))
    BarWord(if (table) "Raw text" else "Table preview", onToggle)
  }
}

@Composable
internal fun RawDocument(content: FileContent.Text, name: String) {
  if (content.partial) TopNote("Preview truncated to the first 256 KiB")
  if (content.source.text.isEmpty()) Notice("This file is empty.")
  else TextFile(content, false, name, remember { TextTools() }, NOWHERE, NOWHERE, {}, Modifier.fillMaxSize(), null)
}

@Composable
private fun TextFile(content: FileContent.Text, isReading: Boolean, path: String, tools: TextTools, line: Int, lineEnd: Int, onArrived: () -> Unit, modifier: Modifier, delimiter: Char?) {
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
    if (delimiter != null) {
      key(source) { DelimitedPreview(source.text, delimiter) }
      return@BoxWithConstraints
    }
    val made = remember(marks, painter, columns) { if (columns == null) SourceLayout(marks, SourceRows.unwrapped(source), painter, density, list) else null }
    var layout by remember { mutableStateOf(made) }
    LaunchedEffect(marks, painter, columns) {
      val before = layout
      if (before != null && before === made) return@LaunchedEffect
      val next = made ?: SourceLayout(marks, withContext(Dispatchers.Default) { SourceRows.wrapped(source, columns!!) }, painter, density, list)
      if (before != null) {
        val topRow = before.topRow
        val topLine = before.rows.line(topRow)
        if (topRow >= next.rows.count || next.rows.line(topRow) != topLine) {
          val (page, offset) = SourceLayout.placeOf(next.rows.row(minOf(topLine, source.lineCount - 1)), painter, height = 0)
          list.requestScrollToItem(page, offset)
        }
      }
      next.width = before?.width ?: 0
      next.height = before?.height ?: height
      next.slide(before?.sideways ?: 0f)
      layout = next
    }
    LaunchedEffect(marks) { withContext(Dispatchers.Default) { SourceColors.scan(path, source.text) { marks.colors = it } } }
    val shown = layout ?: return@BoxWithConstraints
    LaunchedEffect(shown) { tools.layout = shown }
    LaunchedEffect(shown, line, content, isReading) {
      if (line == NOWHERE || shown.rows.source !== source) return@LaunchedEffect
      if (line > source.lineCount && (isReading || content.partial)) return@LaunchedEffect
      val target = minOf(line, source.lineCount) - 1
      pointed = target..maxOf(target, minOf(lineEnd, source.lineCount) - 1)
      shown.slide(-shown.sideways)
      shown.show(shown.rows.row(target))
      onArrived()
    }
    val bottom = WindowInsets.navigationBars.asPaddingValues().calculateBottomPadding() + theme.space.gutter
    SourceView(shown, list, pointed, bottom, onTouched = { pointed = null }, Modifier.fillMaxSize())
  }
}

@Composable
private fun DelimitedPreview(text: String, delimiter: Char) {
  val table by produceState<Result<DelimitedTable>?>(null, text, delimiter) {
    value = try {
      withContext(Dispatchers.Default) { Result.success(text.reader().use { readDelimited(delimiter, it::read) }) }
    } catch (failure: IllegalArgumentException) {
      Result.failure(failure)
    }
  }
  val result = table ?: return SlowNotice()
  val shown = result.getOrNull() ?: return Notice("Table unavailable. Switch to raw text to see the file.")
  TablePreview(shown)
}

@Composable
private fun FindBar(field: TextFieldState, layout: SourceLayout?, onStop: () -> Unit) {
  val marks = layout?.marks
  val current by rememberUpdatedState(layout)
  var searched by remember { mutableStateOf<Marks?>(null) }
  LaunchedEffect(marks) {
    if (marks == null) return@LaunchedEffect
    snapshotFlow { field.text.toString() }.collectLatest { query ->
      val found = withContext(Dispatchers.Default) { findIn(marks.source.text, query) }
      marks.matches = found
      searched = marks
      marks.match = NEVER
      val now = current ?: return@collectLatest
      if (found.count > 0) stand(now, found.firstFrom(now.rows.start(now.topRow)) % found.count)
    }
  }
  BackHandler(onBack = onStop)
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

/** Copy and Share take exactly what is highlighted. Quote takes whole lines, so over part of a line it names them itself. */
@Composable
private fun SelectionBar(core: T3Core, workspace: Workspace, path: String, marks: Marks, onShare: (String) -> Unit) {
  val targets = LocalDraftTargets.current
  val selected = marks.selected ?: return
  val context = LocalContext.current
  val scope = rememberCoroutineScope()
  val theme = Fast.theme
  val lines = remember(marks, selected) { selected.lines(marks.source) }
  val lineWords = if (lines.first == lines.last) "line ${lines.first + 1}" else "lines ${lines.first + 1}–${lines.last + 1}"
  val clear = { marks.selected = null }
  BackHandler(onBack = clear)
  Row(
    Modifier.fillMaxWidth().background(theme.colors.screen).windowInsetsPadding(WindowInsets.navigationBars).padding(start = theme.space.gutter, end = theme.space.unit),
    verticalAlignment = Alignment.CenterVertically,
  ) {
    Txt(if (selected is Selected.Lines) lineWords.replaceFirstChar(Char::uppercaseChar) else "", theme.type.footnote, theme.colors.foregroundMuted, Modifier.weight(1f), maxLines = 1)
    BarWord("Copy") {
      copyToClipboard(context, selected.text(marks.source))
      clear()
    }
    BarWord("Share") { onShare(selected.text(marks.source)) }
    BarWord(if (selected is Selected.Lines) "Quote" else "Quote $lineWords") {
      scope.launch(Dispatchers.Main.immediate) {
        val folder = core.folderOf(workspace.ref).first()
        if (folder != null && folder.root != workspace.root) return@launch tell(context, "Not quoted. This thread works in another folder now.")
        val named = if (folder?.isConfirmed == true) path else FileLinks.absolute(workspace.root, path)
        val quote = quoteOf(named, marks.source, lines.first, lines.last) ?: return@launch tell(context, "That is too long for one message. Select fewer lines.")
        if (!(targets?.append(core, workspace.ref, quote) ?: core.addToDraft(workspace.ref, quote))) return@launch tell(context, "This host is no longer paired.")
        tell(context, "Quoted in your message")
        clear()
      }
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
private fun FileMenu(text: FileContent.Text?, path: String, onLine: (Int) -> Unit, onRead: () -> Unit, onCopy: (String) -> Unit, actions: FileActions?, onClose: () -> Unit) {
  val theme = Fast.theme
  val colors = theme.colors
  var isChoosingLine by remember { mutableStateOf(false) }
  BackHandler(onBack = onClose)
  Box(Modifier.fillMaxSize().background(colors.floatingFill.copy(alpha = 0.6f)).modalBarrier(onClose), contentAlignment = Alignment.BottomCenter) {
    Column(
      Modifier
        .widthIn(max = theme.size.readableMaxWidth)
        .fillMaxWidth()
        .modalBarrier()
        .background(colors.card, theme.radius.cardShape)
        .border(theme.size.hairline, colors.border, theme.radius.cardShape)
        .windowInsetsPadding(WindowInsets.ime.union(WindowInsets.navigationBars))
        .verticalScroll(rememberScrollState())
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
      if (text != null && text.complete) {
        item("Copy file") { onCopy(text.source.text) }
      }
      if (actions != null) {
        item("Open externally", actions.open)
        item("Share file", actions.share)
        item("Save a copy", actions.save)
      }
      item("Load again", onRead)
    }
  }
}
