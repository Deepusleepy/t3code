package dev.deepu.fast.app.files

import android.content.Intent
import android.net.Uri
import androidx.activity.ComponentActivity
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import dev.deepu.fast.app.theme.FastThemeProvider
import java.io.File
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlin.test.assertFails
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34])
class RichPreviewsTest {
  @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

  private fun archive(vararg names: String): File {
    val file = File(compose.activity.cacheDir, "items.zip")
    ZipOutputStream(file.outputStream()).use { zip ->
      for (name in names) {
        zip.putNextEntry(ZipEntry(name))
        if (!name.endsWith('/')) zip.write("hello".encodeToByteArray())
        zip.closeEntry()
      }
    }
    return file
  }

  @Test
  fun readsSizesAndFoldersWithoutExtractingAndStopsAtTheEntryLimit() {
    val result = readArchive(archive("docs/", "docs/info.txt", "../outside.txt", "..\\..\\unsafe.txt"))
    assertEquals(ArchiveEntry("docs", 0, true), result.entries.first())
    assertEquals(ArchiveEntry("docs/info.txt", 5, false), result.entries[1])
    assertEquals(listOf("outside.txt", "unsafe.txt"), result.entries.drop(2).map { it.path })
    assertFalse(result.truncated)
    val capped = readArchive(archive(*Array(501) { "entry-$it" }))
    assertEquals(500, capped.entries.size)
    assertTrue(capped.truncated)
    assertTrue(readArchive(archive()).entries.isEmpty())
    val corrupt = archive("report").apply { writeBytes(readBytes().dropLast(1).toByteArray()) }
    assertFails { readArchive(corrupt) }
  }

  @Test
  fun rendersTablesArchivesAndCorruptFileFallbackWithActions() {
    var file by mutableStateOf(File(compose.activity.cacheDir, "items.csv").apply { writeText("Item,Qty\r\n\"Tea, green\",2\r\nCoffee,3") })
    compose.setContent { FastThemeProvider(dark = true) { RichPreview(file, file.name) } }
    waitFor("Tea, green")
    waitFor("Coffee")
    file = archive("docs/", "docs/notes.txt", "photo.jpg")
    waitFor("docs/notes.txt")
    waitFor("Folder")
    waitFor("5 bytes")
    file = File(compose.activity.cacheDir, "broken.zip").apply { writeText("broken") }
    waitFor("Preview unavailable")
    waitFor("Open externally")
    waitFor("Save")
    waitFor("Share")
    file = File(compose.activity.cacheDir, "locked.pdf").apply { writeText("broken") }
    waitFor("Preview unavailable")
  }

  @Test
  fun givesReceiversReadOnlyAccessToIndependentSanitizedCopies() {
    val context = compose.activity
    val original = File(context.cacheDir, "original").apply { writeText("report") }
    val view = externalIntent(context, original, "../../report.pdf", "application/pdf", false)
    val share = externalIntent(context, original, "report.pdf", "application/pdf", true)
    assertEquals(Intent.ACTION_VIEW, view.action)
    assertEquals(Intent.ACTION_SEND, share.action)
    assertEquals("application/pdf", view.type)
    assertEquals(Intent.FLAG_GRANT_READ_URI_PERMISSION, view.flags)
    assertEquals(Intent.FLAG_GRANT_READ_URI_PERMISSION, share.flags)
    val uri = checkNotNull(view.data)
    assertEquals("${context.packageName}.shared", uri.authority)
    assertEquals("report.pdf", uri.lastPathSegment)
    assertEquals("document", safeName("../.."))
    assertEquals(share.clipData!!.getItemAt(0).uri, share.getParcelableExtra(Intent.EXTRA_STREAM, Uri::class.java))
    assertTrue(uri != share.clipData!!.getItemAt(0).uri)
    original.delete()
    assertEquals("report", context.contentResolver.openInputStream(uri)!!.bufferedReader().use { it.readText() })
  }

  private fun waitFor(text: String) = compose.waitUntil(15000) {
    compose.onAllNodes(hasText(text, substring = true)).fetchSemanticsNodes().isNotEmpty()
  }
}
