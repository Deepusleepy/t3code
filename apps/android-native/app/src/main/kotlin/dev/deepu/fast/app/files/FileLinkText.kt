package dev.deepu.fast.app.files

import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.waitForUpOrCancellation
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.ColorProducer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.TextStyle
import dev.deepu.fast.core.files.FileLink
import dev.deepu.fast.core.files.FileLinks

private const val CODE = "file-code"
private const val URL = "file-url"

/** Compose throws when a screen reader reads an element with 32 of them. */
private const val MAX_ACTIONS = 31

internal fun AnnotatedString.Builder.addFileCode(code: String, start: Int, end: Int) = addStringAnnotation(CODE, code, start, end)

internal fun AnnotatedString.Builder.addFileUrl(url: String, start: Int, end: Int) = addStringAnnotation(URL, url, start, end)

private class LaidOut {
  var layout: TextLayoutResult? = null

  fun fileAt(position: Offset): FileLink? {
    val layout = layout ?: return null
    val near = layout.getOffsetForPosition(position)
    val text = layout.layoutInput.text
    val at = (near - 1..near).firstOrNull { it in text.indices && position in layout.getBoundingBox(it) } ?: return null
    return text.files(at, at + 1).firstOrNull()
  }
}

private fun AnnotatedString.files(start: Int, end: Int): List<FileLink> =
  (getStringAnnotations(CODE, start, end) + getStringAnnotations(URL, start, end)).sortedBy { it.start }.mapNotNull { if (it.tag == CODE) FileLinks.ofCode(it.item) else FileLinks.ofUrl(it.item) }

private fun FileLink.words() = if (line == null) "Open $path" else "Open $path, line $line"

/** Text whose files open on a tap. One listener serves them all, because Compose's own links cost an element each and a reply can name hundreds. */
@Composable
internal fun FileLinkText(text: AnnotatedString, style: TextStyle, color: ColorProducer, modifier: Modifier = Modifier) {
  val openFile = LocalFileLinks.current
  if (openFile == null || !text.hasStringAnnotations(CODE, 0, text.length) && !text.hasStringAnnotations(URL, 0, text.length)) {
    BasicText(text, modifier, style = style, color = color)
    return
  }
  val laid = remember { LaidOut() }
  BasicText(
    text,
    modifier
      .pointerInput(laid, openFile) {
        awaitEachGesture {
          val file = laid.fileAt(awaitFirstDown().position) ?: return@awaitEachGesture
          val up = withTimeoutOrNull(viewConfiguration.longPressTimeoutMillis) { waitForUpOrCancellation() } ?: return@awaitEachGesture
          up.consume()
          openFile(file)
        }
      }
      .semantics { customActions = text.files(0, text.length).distinct().take(MAX_ACTIONS).map { file -> CustomAccessibilityAction(file.words()) { openFile(file); true } } },
    style = style,
    color = color,
    onTextLayout = { laid.layout = it },
  )
}
