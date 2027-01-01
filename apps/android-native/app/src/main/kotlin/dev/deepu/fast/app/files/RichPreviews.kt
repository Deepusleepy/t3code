package dev.deepu.fast.app.files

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
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.runtime.Composable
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
import dev.deepu.fast.core.files.readDelimited
import java.io.File
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.withContext

private sealed interface Preview {
  class Page(val bitmap: Bitmap, val count: Int) : Preview
  class Table(val table: DelimitedTable) : Preview
  class Zip(val archive: Archive) : Preview
  data object External : Preview
  data object Failed : Preview
}

private fun renderPage(file: File, number: Int): Preview.Page {
  ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY).use { descriptor ->
    PdfRenderer(descriptor).use { renderer ->
      renderer.openPage(number).use { page ->
        require(page.width > 0 && page.height > 0)
        val scale = minOf(1600.0 / page.width, 2400.0 / page.height)
        val bitmap = Bitmap.createBitmap((page.width * scale).toInt().coerceIn(1, 1600), (page.height * scale).toInt().coerceIn(1, 2400), Bitmap.Config.ARGB_8888)
        try {
          bitmap.eraseColor(Color.WHITE)
          page.render(bitmap, null, null, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)
          return Preview.Page(bitmap, renderer.pageCount)
        } catch (failure: Exception) {
          bitmap.recycle()
          throw failure
        }
      }
    }
  }
}

@Composable
fun RichPreview(file: File, name: String, modifier: Modifier = Modifier, mime: String = mimeOfFile(name)) {
  val actions = rememberFileActions(name, mime) { file }
  var page by rememberSaveable(file) { mutableIntStateOf(0) }
  Column(modifier.fillMaxSize().background(Fast.colors.screen).windowInsetsPadding(WindowInsets.navigationBars)) {
    Box(Modifier.weight(1f).fillMaxWidth(), contentAlignment = Alignment.Center) {
      key(file, page, mime) {
        var shown by remember { mutableStateOf<Preview?>(null) }
        LaunchedEffect(Unit) {
          withFrameNanos { }
          var rendered: Preview? = null
          try {
            withContext(Dispatchers.IO) {
              rendered = when {
                mime == "application/pdf" || name.endsWith(".pdf", true) -> renderPage(file, page)
                mime == "application/zip" || name.endsWith(".zip", true) -> Preview.Zip(readArchive(file))
                mime == "text/csv" || mime == "text/tab-separated-values" || name.endsWith(".csv", true) || name.endsWith(".tsv", true) -> {
                  val separator = if (mime == "text/tab-separated-values" || name.endsWith(".tsv", true)) '\t' else ','
                  Preview.Table(file.bufferedReader().use { readDelimited(separator, it::read) })
                }
                else -> Preview.External
              }
            }
            shown = rendered
            awaitCancellation()
          } catch (cancelled: CancellationException) {
            throw cancelled
          } catch (_: Exception) {
            shown = Preview.Failed
          } finally {
            (rendered as? Preview.Page)?.bitmap?.recycle()
          }
        }
        when (val preview = shown) {
          null -> Notice("Loading…")
          Preview.Failed -> Notice("Preview unavailable. Open this file in another app or save a copy.")
          Preview.External -> Notice("Open this file in another app or save a copy.")
          is Preview.Table -> TablePreview(preview.table)
          is Preview.Zip -> ArchivePreview(preview.archive)
          is Preview.Page -> Column(Modifier.fillMaxSize()) {
            Image(preview.bitmap.asImageBitmap(), "Page ${page + 1}", Modifier.weight(1f).fillMaxWidth())
            Row(Modifier.fillMaxWidth(), Arrangement.SpaceEvenly, Alignment.CenterVertically) {
              Action("Previous", page > 0) { page-- }
              Txt("${page + 1} / ${preview.count}", Fast.type.labelTnum, Fast.colors.foreground)
              Action("Next", page + 1 < preview.count) { page++ }
            }
          }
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
private fun Action(label: String, enabled: Boolean = true, onClick: () -> Unit) {
  Pressable(onClick, Modifier.heightIn(min = Fast.size.touch).padding(horizontal = Fast.space.unit * 3), enabled) {
    Txt(label, Fast.type.footnoteMedium, Fast.colors.primaryText, maxLines = 1)
  }
}

@Composable
private fun TablePreview(table: DelimitedTable) {
  val rows = table.rows
  if (rows.isEmpty()) return Notice(if (table.truncated) "Table exceeds the preview limit." else "This file is empty.")
  val columns = remember(table) { rows.maxOf { it.size } }
  Column(Modifier.fillMaxSize()) {
    TopNote("${rows.size} rows · $columns columns" + if (table.truncated) " · Preview truncated" else "")
    LazyColumn(Modifier.fillMaxSize().horizontalScroll(rememberScrollState())) {
      items(rows.size) { index ->
        Row(Modifier.background(if (index % 2 == 0) Fast.colors.subtle else Fast.colors.screen)) {
          repeat(columns) { column ->
            Txt(
              rows[index].getOrNull(column).orEmpty(),
              if (index == 0) Fast.type.labelMedium else Fast.type.label,
              Fast.colors.foreground,
              Modifier.width(Fast.space.unit * 38).padding(Fast.space.unit * 2),
              maxLines = 3,
            )
          }
        }
      }
    }
  }
}

@Composable
private fun ArchivePreview(archive: Archive) {
  if (archive.entries.isEmpty() && !archive.truncated) return Notice("This archive is empty.")
  Column(Modifier.fillMaxSize()) {
    TopNote("${archive.entries.size} entries" + if (archive.truncated) " · Preview truncated at the entry or size limit" else "")
    LazyColumn(Modifier.fillMaxSize()) {
      items(archive.entries) { entry ->
        Row(
          Modifier.fillMaxWidth().padding(horizontal = Fast.space.gutter, vertical = Fast.space.unit * 2),
          Arrangement.spacedBy(Fast.space.unit * 2),
          Alignment.CenterVertically,
        ) {
          Txt(if (entry.folder) "Folder" else "File", Fast.type.captionMedium, Fast.colors.primaryText,
            Modifier.background(Fast.colors.subtle, Fast.radius.codeShape).padding(Fast.space.unit))
          Txt(entry.path, Fast.type.label, Fast.colors.foreground, Modifier.weight(1f), maxLines = 3)
          if (!entry.folder) Txt(byteWords(entry.size), Fast.type.labelTnum, Fast.colors.foregroundMuted)
        }
      }
    }
  }
}
