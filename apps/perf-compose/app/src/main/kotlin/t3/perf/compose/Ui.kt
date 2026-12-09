package t3.perf.compose

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.testTagsAsResourceId
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import org.commonmark.ext.gfm.strikethrough.Strikethrough
import org.commonmark.node.BlockQuote
import org.commonmark.node.BulletList
import org.commonmark.node.Code
import org.commonmark.node.Emphasis
import org.commonmark.node.FencedCodeBlock
import org.commonmark.node.HardLineBreak
import org.commonmark.node.Heading
import org.commonmark.node.HtmlBlock
import org.commonmark.node.HtmlInline
import org.commonmark.node.IndentedCodeBlock
import org.commonmark.node.Link
import org.commonmark.node.ListItem
import org.commonmark.node.Node
import org.commonmark.node.OrderedList
import org.commonmark.node.Paragraph
import org.commonmark.node.SoftLineBreak
import org.commonmark.node.StrongEmphasis
import org.commonmark.node.Text
import org.commonmark.node.ThematicBreak
import t3.perf.core.Markdown
import t3.perf.core.ThreadRow

private object Palette {
  val background = Color(0xFF0E0E10)
  val surface = Color(0xFF1A1A1E)
  val text = Color(0xFFECECEF)
  val muted = Color(0xFF8E8E96)
  val accent = Color(0xFF7AA2FF)
  val code = Color(0xFF232329)
  val userBubble = Color(0xFF2A2A31)
  val working = Color(0xFF4ADE80)
}

private val body = TextStyle(color = Palette.text, fontSize = 15.sp, lineHeight = 21.sp)
private val mono = TextStyle(color = Palette.text, fontSize = 13.sp, lineHeight = 18.sp, fontFamily = FontFamily.Monospace)
private val small = TextStyle(color = Palette.muted, fontSize = 12.sp)

@Composable
fun App(state: AppState) {
  Box(
    Modifier
      .fillMaxSize()
      .background(Palette.background)
      .semantics { testTagsAsResourceId = true }
      .safeDrawingPadding(),
  ) {
    when (val screen = state.screen) {
      Screen.Home -> HomeScreen(state)
      is Screen.Thread -> {
        BackHandler { state.goHome() }
        ThreadScreen(state, screen.id)
      }
    }
  }
}

@Composable
private fun HomeScreen(state: AppState) {
  Column(Modifier.fillMaxSize()) {
    Header("Threads", state.connection)
    LazyColumn(Modifier.fillMaxSize().testTag("home-list")) {
      items(state.threads, key = { it.id }) { thread -> ThreadListRow(thread) { state.openThread(thread.id) } }
    }
  }
}

@Composable
private fun Header(title: String, status: String, onBack: (() -> Unit)? = null) {
  Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 12.dp)) {
    if (onBack != null) {
      BasicText("‹", Modifier.clickable(onClick = onBack).padding(end = 12.dp).testTag("back"), style = body.copy(fontSize = 22.sp))
    }
    BasicText(title, Modifier.weight(1f), style = body.copy(fontSize = 20.sp, fontWeight = FontWeight.SemiBold), maxLines = 1, overflow = TextOverflow.Ellipsis)
    BasicText(status, style = small)
  }
}

@Composable
private fun ThreadListRow(thread: ThreadRow, onClick: () -> Unit) {
  Row(
    Modifier
      .fillMaxWidth()
      .clickable(onClick = onClick)
      .testTag("thread-${thread.id}")
      .drawWithContent { drawContent(); Perf.homeRowDrawn() }
      .padding(horizontal = 16.dp, vertical = 10.dp),
  ) {
    Box(
      Modifier.padding(top = 6.dp, end = 10.dp).size(8.dp).clip(CircleShape)
        .background(if (thread.status == "running" || thread.status == "working") Palette.working else Palette.surface),
    )
    Column(Modifier.weight(1f)) {
      BasicText(
        thread.title, style = body.copy(color = if (thread.settled) Palette.muted else Palette.text),
        maxLines = 1, overflow = TextOverflow.Ellipsis,
      )
      BasicText(
        listOfNotNull(thread.projectId, thread.branch, thread.status).joinToString(" · "),
        style = small, maxLines = 1, overflow = TextOverflow.Ellipsis,
      )
    }
  }
}

@Composable
private fun ThreadScreen(state: AppState, threadId: String) {
  val title = state.threads.firstOrNull { it.id == threadId }?.title ?: threadId
  val listState = rememberLazyListState()
  Column(Modifier.fillMaxSize()) {
    Header(title, state.connection) { state.goHome() }
    // Reverse layout: index 0 is the newest row and the list opens at the bottom.
    val rows = state.timeline
    LazyColumn(
      Modifier.fillMaxSize().testTag("timeline"),
      state = listState,
      reverseLayout = true,
      verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
      items(count = rows.size, key = { rows[rows.size - 1 - it].id }) { index ->
        val item = rows[rows.size - 1 - index]
        Box(Modifier.drawWithContent { drawContent(); Perf.threadRowDrawn(threadId, rows.size) }) {
          TimelineRow(item)
        }
      }
    }
  }
}

@Composable
private fun TimelineRow(item: ItemUi) {
  val row = item.row
  when (row.type) {
    "user_message" -> Box(Modifier.fillMaxWidth().padding(horizontal = 16.dp), contentAlignment = androidx.compose.ui.Alignment.CenterEnd) {
      Box(Modifier.clip(RoundedCornerShape(14.dp)).background(Palette.userBubble).padding(12.dp)) {
        BasicText(row.text, style = body)
      }
    }
    "assistant_message", "proposed_plan" -> {
      val doc = item.streamDoc ?: remember(row.text) {
        MdDoc(Markdown.blocks(row.text).mapIndexed { i, node -> MdBlock(node, i) })
      }
      Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp)) {
        MarkdownDoc(doc)
        if (row.streaming) BasicText("●", style = small.copy(color = Palette.working))
      }
    }
    else -> Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp)) {
      BasicText(
        "${row.type.replace('_', ' ')}${row.title?.let { " · $it" } ?: ""}${if (row.text.isNotEmpty()) " · " + row.text.take(120).replace('\n', ' ') else ""}",
        style = small, maxLines = 2, overflow = TextOverflow.Ellipsis,
      )
    }
  }
}

// ---- markdown --------------------------------------------------------------------------------

@Composable
private fun MarkdownDoc(doc: MdDoc) {
  Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
    for (block in doc.blocks) {
      androidx.compose.runtime.key(block.key) { MdBlockView(block) }
    }
  }
}

@Composable
private fun MdBlockView(block: MdBlock) = MdNode(block.node)

@Composable
private fun MdNode(node: Node) {
  when (node) {
    is Paragraph -> BasicText(remember(node) { inline(node) }, style = body)
    is Heading -> BasicText(
      remember(node) { inline(node) },
      style = body.copy(fontWeight = FontWeight.SemiBold, fontSize = (22 - node.level * 2).coerceAtLeast(15).sp),
    )
    is BulletList, is OrderedList -> Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
      var n = (node as? OrderedList)?.markerStartNumber ?: 1
      var child = node.firstChild
      while (child != null) {
        val marker = if (node is OrderedList) "${n++}." else "•"
        if (child is ListItem) ListItemView(marker, child)
        child = child.next
      }
    }
    is FencedCodeBlock -> CodeBlock(node.literal)
    is IndentedCodeBlock -> CodeBlock(node.literal)
    is HtmlBlock -> CodeBlock(node.literal)
    is BlockQuote -> Row {
      Box(Modifier.width(3.dp).height(20.dp).background(Palette.muted))
      Spacer(Modifier.width(8.dp))
      Column { Children(node) }
    }
    is ThematicBreak -> Box(Modifier.fillMaxWidth().height(1.dp).background(Palette.surface))
    else -> BasicText(remember(node) { inline(node) }, style = body)
  }
}

@Composable
private fun Children(node: Node) {
  var child = node.firstChild
  while (child != null) {
    MdNode(child)
    child = child.next
  }
}

@Composable
private fun ListItemView(marker: String, item: ListItem) {
  Row {
    BasicText(marker, Modifier.width(22.dp), style = body.copy(color = Palette.muted))
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) { Children(item) }
  }
}

@Composable
private fun CodeBlock(code: String) {
  Box(
    Modifier.fillMaxWidth().clip(RoundedCornerShape(8.dp)).background(Palette.code)
      .horizontalScroll(rememberScrollState()).padding(10.dp),
  ) {
    BasicText(code.trimEnd('\n'), style = mono, softWrap = false)
  }
}

private fun inline(node: Node): AnnotatedString = buildAnnotatedString { appendInline(node) }

private fun AnnotatedString.Builder.appendInline(parent: Node) {
  var child = parent.firstChild
  while (child != null) {
    when (child) {
      is Text -> append(child.literal)
      is Code -> withStyle(SpanStyle(fontFamily = FontFamily.Monospace, background = Palette.code)) { append(child.literal) }
      is StrongEmphasis -> withStyle(SpanStyle(fontWeight = FontWeight.Bold)) { appendInline(child) }
      is Emphasis -> withStyle(SpanStyle(fontStyle = FontStyle.Italic)) { appendInline(child) }
      is Strikethrough -> withStyle(SpanStyle(textDecoration = TextDecoration.LineThrough)) { appendInline(child) }
      is Link -> withStyle(SpanStyle(color = Palette.accent, textDecoration = TextDecoration.Underline)) { appendInline(child) }
      is SoftLineBreak -> append(' ')
      is HardLineBreak -> append('\n')
      is HtmlInline -> append(child.literal)
      else -> appendInline(child)
    }
    child = child.next
  }
}
