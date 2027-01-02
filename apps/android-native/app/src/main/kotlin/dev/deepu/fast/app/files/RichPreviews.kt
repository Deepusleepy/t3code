package dev.deepu.fast.app.files

import androidx.compose.runtime.DisposableEffect
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.foundation.layout.PaddingValues
import dev.deepu.fast.app.ui.PageOverlay
import androidx.compose.runtime.rememberCoroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.job
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.pdf.PdfRenderer
import android.os.ParcelFileDescriptor
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.rememberScrollState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.NonRestartableComposable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asImageBitmap
import dev.deepu.fast.app.theme.Fast
import dev.deepu.fast.app.ui.Pressable
import dev.deepu.fast.app.ui.Txt
import dev.deepu.fast.core.files.DelimitedTable
import dev.deepu.fast.core.files.FileContent
import dev.deepu.fast.core.files.SourceText
import dev.deepu.fast.core.files.readDelimited
import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.CharBuffer
import java.nio.charset.CodingErrorAction
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

private sealed interface Preview {
  class Table(val table: DelimitedTable) : Preview
  class Raw(val content: FileContent.Text) : Preview
  class Zip(val archive: Archive) : Preview
  data object External : Preview
  data object Failed : Preview
}

internal fun readRawPreview(file: File): FileContent.Text = RandomAccessFile(file, "r").use { input ->
  val length = input.length()
  val bytes = ByteArray(minOf(length, 256L * 1024).toInt())
  input.readFully(bytes)
  val partial = length > bytes.size
  val chars = CharBuffer.allocate(bytes.size)
  val decoder = Charsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPLACE)
  decoder.decode(ByteBuffer.wrap(bytes), chars, !partial)
  chars.flip()
  FileContent.Text(SourceText(chars.toString().removePrefix("\uFEFF")), length, partial, outside = false)
}

private class PdfPage(val bitmap: Bitmap, val count: Int)

private fun openPdf(file: File): PdfRenderer {
  val descriptor = ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY)
  return try {
    PdfRenderer(descriptor)
  } catch (failure: Throwable) {
    descriptor.close()
    throw failure
  }
}

private fun PdfRenderer.renderPage(number: Int): PdfPage = openPage(number).use { page ->
  require(page.width > 0 && page.height > 0)
  val scale = 1600.0 / maxOf(page.width, page.height)
  val width = (page.width * scale).toInt().coerceIn(1, 1600)
  val height = (page.height * scale).toInt().coerceIn(1, 1600)
  val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
  try {
    bitmap.eraseColor(Color.WHITE)
    page.render(bitmap, null, null, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)
    PdfPage(bitmap, pageCount)
  } catch (failure: Throwable) {
    bitmap.recycle()
    throw failure
  }
}

@Composable
private fun PdfPreview(file: File, number: Int, change: (Int) -> Unit) = key(file) {
  val renderer = remember { lazy { openPdf(file) } }
  val renderDispatcher = remember { Dispatchers.IO.limitedParallelism(1) }
  val scope = rememberCoroutineScope()
  DisposableEffect(Unit) {
    onDispose {
      scope.coroutineContext.job.invokeOnCompletion {
        if (renderer.isInitialized()) renderer.value.close()
      }
    }
  }
  var shown by remember(number) { mutableStateOf<PdfPage?>(null) }
  var failed by remember(number) { mutableStateOf(false) }
  DisposableEffect(number) {
    val render = scope.launch {
      var pending: PdfPage? = null
      try {
        withContext(renderDispatcher) { pending = renderer.value.renderPage(number) }
        shown = pending
        pending = null
      } catch (cancelled: CancellationException) {
        throw cancelled
      } catch (_: Exception) {
        failed = true
      } finally {
        pending?.bitmap?.recycle()
      }
    }
    onDispose {
      render.cancel()
    }
  }
  when (val preview = shown) {
    null -> Notice(if (failed) "Preview unavailable. Open this file in another app or save a copy." else "Loading…")
    else -> Column(Modifier.fillMaxSize()) {
      val bitmap = remember(preview.bitmap) { preview.bitmap.asImageBitmap() }
      Image(bitmap, "Page ${number + 1}", Modifier.weight(1f).fillMaxWidth())
      Row(Modifier.fillMaxWidth(), Arrangement.SpaceEvenly, Alignment.CenterVertically) {
        Action("Previous", number > 0) { change(number - 1) }
        Txt("${number + 1} / ${preview.count}", Fast.type.labelTnum, Fast.colors.foreground)
        Action("Next", number + 1 < preview.count) { change(number + 1) }
      }
    }
  }
}

@Composable
fun RichPreview(file: File, name: String, modifier: Modifier = Modifier, mime: String = mimeOfFile(name), top: Dp = 0.dp) {
  val actions = rememberFileActions(name, FileContent.Document(file.path, outside = false), mime)
  var page by rememberSaveable(file) { mutableIntStateOf(0) }
  Column(modifier.fillMaxSize().background(Fast.colors.screen).windowInsetsPadding(WindowInsets.navigationBars)) {
    val pdf = mime == "application/pdf" || name.endsWith(".pdf", true)
    val zip = mime == "application/zip" || name.endsWith(".zip", true)
    val delimiter = when {
      pdf || zip -> null
      mime == "text/tab-separated-values" || name.endsWith(".tsv", true) -> '\t'
      mime == "text/csv" || name.endsWith(".csv", true) -> ','
      else -> null
    }
    var raw by rememberSaveable(file, name, mime) { mutableStateOf(false) }
    val inset = if (delimiter == null) top else top + 48.dp
    if (delimiter != null) PageOverlay {
      Box(Modifier.padding(top = top)) { TableModeBar(!raw) { raw = !raw } }
    }
    Box(Modifier.weight(1f).fillMaxWidth(), contentAlignment = Alignment.Center) {
      if (pdf) Box(Modifier.padding(top = top)) { PdfPreview(file, page) { page = it } } else key(file, name, mime, raw) {
        var shown by remember { mutableStateOf<Preview?>(null) }
        LaunchedEffect(Unit) {
          withFrameNanos { }
          try {
            shown = withContext(Dispatchers.IO) {
              when {
                zip -> Preview.Zip(readArchive(file))
                raw -> Preview.Raw(readRawPreview(file))
                delimiter != null -> Preview.Table(file.bufferedReader().use { readDelimited(delimiter, it::read) })
                else -> Preview.External
              }
            }
          } catch (cancelled: CancellationException) {
            throw cancelled
          } catch (_: Exception) {
            shown = Preview.Failed
          }
        }
        when (val preview = shown) {
          null -> Notice("Loading…")
          Preview.Failed -> Notice("Preview unavailable. Open this file in another app or save a copy.")
          Preview.External -> Notice("Open this file in another app or save a copy.")
          is Preview.Raw -> Column(Modifier.fillMaxSize()) { RawDocument(preview.content, name, inset) }
          is Preview.Table -> TablePreview(preview.table, inset)
          is Preview.Zip -> ArchivePreview(preview.archive, inset)
        }
      }
    }
    Row(Modifier.fillMaxWidth().background(Fast.colors.subtle).horizontalScroll(rememberScrollState()), Arrangement.SpaceEvenly) {
      Action("Open externally", onClick = actions.open)
      Action("Share", onClick = actions.share)
      Action("Save", onClick = actions.save)
    }
  }
}

@Composable
@NonRestartableComposable
private fun Action(label: String, enabled: Boolean = true, onClick: () -> Unit) {
  Pressable(onClick, Modifier.heightIn(min = Fast.size.touch).padding(horizontal = Fast.space.unit * 3), enabled) {
    Txt(label, Fast.type.footnoteMedium, Fast.colors.primaryText, maxLines = 1)
  }
}

@Composable
internal fun TablePreview(table: DelimitedTable, top: Dp = 0.dp) {
  val rows = table.rows
  if (rows.isEmpty()) return Notice(if (table.truncated) "Table exceeds the preview limit." else "This file is empty.")
  val columns = remember(table) { rows.maxOf { it.size } }
  Column(Modifier.fillMaxSize()) {
    val even = Modifier.background(Fast.colors.subtle)
    val odd = Modifier.background(Fast.colors.screen)
    val cell = Modifier.width(Fast.space.unit * 38).padding(Fast.space.unit * 2)
    LazyColumn(Modifier.fillMaxSize().horizontalScroll(rememberScrollState()), contentPadding = PaddingValues(top = top)) {
      item { TopNote("${rows.size} rows · $columns columns" + if (table.truncated) " · Preview truncated" else "") }
      items(rows.size, key = { it }, contentType = { if (it == 0) "header" else "row" }) { index ->
        Row(if (index % 2 == 0) even else odd) {
          repeat(columns) { column ->
            Txt(
              rows[index].getOrNull(column).orEmpty(),
              if (index == 0) Fast.type.labelMedium else Fast.type.label,
              Fast.colors.foreground,
              cell,
              maxLines = 3,
            )
          }
        }
      }
    }
  }
}

@Composable
private fun ArchivePreview(archive: Archive, top: Dp) {
  if (archive.entries.isEmpty() && !archive.truncated) return Notice("This archive is empty.")
  Column(Modifier.fillMaxSize()) {
    val row = Modifier.fillMaxWidth().padding(horizontal = Fast.space.gutter, vertical = Fast.space.unit * 2)
    val badge = Modifier.background(Fast.colors.subtle, Fast.radius.codeShape).padding(Fast.space.unit)
    val spacing = Arrangement.spacedBy(Fast.space.unit * 2)
    LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(top = top)) {
      item { TopNote("${archive.entries.size} entries" + if (archive.truncated) " · Preview truncated at the entry or size limit" else "") }
      itemsIndexed(archive.entries, key = { index, _ -> index }, contentType = { _, entry -> entry.folder }) { _, entry ->
        Row(
          row,
          spacing,
          Alignment.CenterVertically,
        ) {
          Txt(if (entry.folder) "Folder" else "File", Fast.type.captionMedium, Fast.colors.primaryText, badge)
          Txt(entry.path, Fast.type.label, Fast.colors.foreground, Modifier.weight(1f), maxLines = 3)
          if (!entry.folder) Txt(byteWords(entry.size), Fast.type.labelTnum, Fast.colors.foregroundMuted)
        }
      }
    }
  }
}
