package dev.deepu.fast.app.files

import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.ContextWrapper
import android.content.Intent
import android.net.Uri
import android.os.Looper
import androidx.activity.ComponentActivity
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.junit4.StateRestorationTester
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.core.content.FileProvider
import dev.deepu.fast.app.theme.FastThemeProvider
import dev.deepu.fast.core.files.FileContent
import dev.deepu.fast.core.files.SourceText
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.RandomAccessFile
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlin.test.assertFails
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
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
  fun readsSizesAndFoldersWithoutExtractingAndStopsAtTheEntryLimit() = runBlocking {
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
    Unit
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
  fun largeDelimitedDocumentsToggleToABoundedUtf8PrefixAndBack() {
    val file = File(compose.activity.cacheDir, "large.tsv")
    val header = "Item\tQty\nTea\t2\n"
    val prefix = header + "x".repeat(256 * 1024 - header.length - 1)
    RandomAccessFile(file, "rw").use {
      it.write((prefix + "€").encodeToByteArray())
      it.setLength(9L * 1024 * 1024)
    }
    assertEquals(prefix, readRawPreview(file).source.text)
    compose.setContent { FastThemeProvider(dark = false) { RichPreview(file, file.name) } }
    waitFor("Tea")
    compose.onNodeWithText("Raw text").performClick()
    waitFor("Preview truncated to the first 256 KiB")
    waitFor("Item\tQty")
    compose.onNodeWithText("Table preview").performClick()
    waitFor("Tea")
    compose.onNodeWithText("Qty").assertExists()
  }

  @Test
  fun givesReceiversReadOnlyAccessToIndependentSanitizedCopies() {
    Robolectric.setupContentProvider(FileProvider::class.java)
    val context = compose.activity
    val original = File(context.cacheDir, "original").apply { writeText("report") }
    val source = FileContent.Document(original.path, false)
    launch { launchExternal(context, source, "../../report.pdf", "application/pdf", false) }.getOrThrow()
    val view = shadowOf(context).nextStartedActivity
    launch { launchExternal(context, source, "report.pdf", "application/pdf", true) }.getOrThrow()
    val share = checkNotNull(shadowOf(context).nextStartedActivity.getParcelableExtra(Intent.EXTRA_INTENT, Intent::class.java))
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

  @Test
  fun saveKeepsTheTextFromWhenTheDestinationPickerOpened() {
    fun revision(text: String) = FileContent.Text(SourceText(text), text.length.toLong(), partial = false, outside = false)
    var content by mutableStateOf(revision("displayed"))
    lateinit var actions: FileActions
    val restoration = StateRestorationTester(compose)
    restoration.setContent { actions = rememberFileActions("note.txt", content) }
    compose.runOnIdle { actions.save() }
    compose.waitUntil(10000) { shadowOf(compose.activity).peekNextStartedActivityForResult() != null }
    val request = shadowOf(compose.activity).nextStartedActivityForResult
    val uri = Uri.parse("content://documents/note")
    val output = ByteArrayOutputStream()
    shadowOf(compose.activity.contentResolver).registerOutputStream(uri, output)
    compose.runOnIdle { content = revision("replacement") }
    restoration.emulateSavedInstanceStateRestore()
    compose.runOnIdle {
      assertTrue(compose.activity.activityResultRegistry.dispatchResult(request.requestCode, Activity.RESULT_OK, Intent().setData(uri)))
    }
    compose.waitUntil(10000) { compose.runOnIdle { output.size() > 0 } }
    assertEquals("displayed", output.toString("UTF-8"))
  }

  @Test
  fun failedLaunchDiscardsOnlyItsExportAndSweepsOtherBoots() {
    Robolectric.setupContentProvider(FileProvider::class.java)
    val context = object : ContextWrapper(compose.activity) {
      override fun startActivity(intent: Intent) = throw ActivityNotFoundException()
    }
    val active = sharedDirectory(context, "exports").resolve("kept").apply { writeText("active") }
    val old = context.cacheDir.resolve("shared/old")
    old.resolve("captures/id").mkdirs()
    old.resolve("captures/id/photo.jpg").writeText("old")
    val source = FileContent.Document(active.path, false)
    val result = launch { launchExternal(context, source, "file.pdf", "application/pdf", false) }
    assertTrue(result.exceptionOrNull() is ActivityNotFoundException)
    assertFalse(old.exists())
    assertEquals(listOf(active), context.cacheDir.resolve("shared").walk().filter { it.isFile }.toList())
  }

  private fun launch(action: suspend () -> Unit): Result<Unit> {
    val result = CoroutineScope(Dispatchers.Main).async { runCatching { action() } }
    compose.waitUntil(15000) {
      shadowOf(Looper.getMainLooper()).idle()
      result.isCompleted
    }
    return runBlocking { result.await() }
  }

  private fun waitFor(text: String) = compose.waitUntil(15000) {
    compose.onAllNodes(hasText(text, substring = true)).fetchSemanticsNodes().isNotEmpty()
  }
}
