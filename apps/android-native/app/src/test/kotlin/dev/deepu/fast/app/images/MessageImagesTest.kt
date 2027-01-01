package dev.deepu.fast.app.images

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import androidx.activity.ComponentActivity
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.StateRestorationTester
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onFirst
import androidx.compose.ui.test.performClick
import androidx.compose.ui.unit.dp
import androidx.core.graphics.createBitmap
import androidx.core.graphics.get
import dev.deepu.fast.app.theme.FastThemeProvider
import dev.deepu.fast.app.unused
import dev.deepu.fast.core.EnvironmentId
import dev.deepu.fast.core.attach.ImageFile
import dev.deepu.fast.core.attach.ImageRef
import dev.deepu.fast.core.present.AttachmentChip
import dev.deepu.fast.core.runtime.EnvironmentModel
import dev.deepu.fast.core.runtime.T3Core
import java.io.File
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class MessageImagesTest {
  @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

  private val red = photo(Color.RED)
  private val blue = photo(Color.BLUE)
  private val hostFiles = HashMap<String, File>()
  private val asks = ArrayList<String>()
  private val replaced = ArrayList<String>()
  private val restoration = StateRestorationTester(compose)
  private var hold: CompletableDeferred<Unit>? = null

  private inner class Host(unused: T3Core) : T3Core by unused {
    override val environments = MutableStateFlow(emptyList<EnvironmentModel>())

    override suspend fun imageFile(environment: EnvironmentId, ref: ImageRef): ImageFile? {
      asks += ref.attachmentId
      hold?.await()
      return hostFiles[ref.attachmentId]?.let { ImageFile(it.path, null) }
    }

    override suspend fun imageUnreadable(environment: EnvironmentId, ref: ImageRef) {
      replaced += ref.attachmentId
      hostFiles[ref.attachmentId] = blue
    }
  }

  private val robolectricDecodesOneAtATime = Dispatchers.IO.limitedParallelism(1)

  private var chips by mutableStateOf(emptyList<AttachmentChip>())

  private fun show(vararg shown: AttachmentChip) {
    chips = shown.toList()
    val pictures = Pictures(Host(unused()), null, compose.activity, 8 * 1024 * 1024, robolectricDecodesOneAtATime)
    restoration.setContent {
      FastThemeProvider {
        CompositionLocalProvider(LocalPictures provides pictures, LocalImageHost provides EnvironmentId("host")) { MessageImages("m1", chips) }
      }
    }
  }

  private fun chip(id: String, name: String, sentAs: Int? = null) = AttachmentChip(id, name, "image/png", isImage = true, sizeBytes = 100, sentAs = sentAs)

  private fun photo(color: Int): File =
    File.createTempFile("photo", ".png").apply {
      deleteOnExit()
      outputStream().use { out -> createBitmap(64, 64).apply { eraseColor(color) }.compress(Bitmap.CompressFormat.PNG, 100, out) }
    }

  private fun drawn(name: String, fraction: Float = 0.5f): Int {
    val bounds = compose.onAllNodes(hasContentDescription(name)).onFirst().fetchSemanticsNode().boundsInWindow
    val at = bounds.center.copy(y = bounds.top + bounds.height * fraction)
    return compose.runOnIdle {
      val window = compose.activity.window.decorView
      createBitmap(window.width, window.height).also { window.draw(Canvas(it)) }[at.x.toInt(), at.y.toInt()]
    }
  }

  private fun waitFor(name: String, color: Int) = compose.waitUntil(WAIT_MS) { drawn(name) == color }

  @Test
  fun localAndHostDocumentsEachUseOneFileChipWithoutEagerDownloads() {
    show(
      AttachmentChip("local-file", "notes.pdf", "application/pdf", isImage = true, sizeBytes = 17),
      AttachmentChip("remote-file", "list.csv", "text/csv", isImage = false, sizeBytes = 32),
    )
    compose.onNode(hasText("list.csv")).assertExists()
    compose.onNode(hasText("32 bytes")).assertExists()
    compose.onNode(hasContentDescription("list.csv")).assertDoesNotExist()
    compose.onNode(hasText("notes.pdf")).assertExists()
    compose.onNode(hasText("17 bytes")).assertExists()
    compose.onNode(hasContentDescription("notes.pdf")).assertDoesNotExist()
    assertEquals(emptyList<String>(), asks)
    compose.onNode(hasText("notes.pdf")).performClick()
    compose.waitUntil(WAIT_MS) { compose.runOnIdle { asks == listOf("local-file") } }
  }

  @Test
  fun portraitScreenshotsShowBothEndsEvenWhenTheCenterIsBlack() {
    val screenshot = createBitmap(909, 2000)
    screenshot.eraseColor(Color.BLACK)
    val canvas = Canvas(screenshot)
    val paint = android.graphics.Paint()
    paint.color = Color.RED
    canvas.drawRect(0f, 0f, 909f, 400f, paint)
    paint.color = Color.BLUE
    canvas.drawRect(0f, 1600f, 909f, 2000f, paint)
    hostFiles["portrait"] = File.createTempFile("portrait", ".png").apply {
      deleteOnExit()
      outputStream().use { screenshot.compress(Bitmap.CompressFormat.PNG, 100, it) }
    }
    show(chip("portrait", "Screenshot"))
    compose.waitUntil(WAIT_MS) { drawn("Screenshot", 0.1f) == Color.RED }
    assertEquals(Color.BLACK, drawn("Screenshot"))
    assertEquals(Color.BLUE, drawn("Screenshot", 0.9f))
  }

  @Test
  fun aLargeOriginalIsDecodedAndCachedAtThumbnailSize() {
    val photo = File.createTempFile("large", ".png").apply {
      deleteOnExit()
      outputStream().use { createBitmap(2048, 1024).compress(Bitmap.CompressFormat.PNG, 100, it) }
    }
    val pictures = Pictures(Host(unused()), null, compose.activity, 8 * 1024 * 1024)
    compose.setContent {
      FastThemeProvider {
        CompositionLocalProvider(LocalPictures provides pictures) {
          ImageThumb("large", 512.dp, "Photo", {}) { photo.path }
        }
      }
    }
    compose.waitUntil(WAIT_MS) { pictures.cached("large") != null }
    val thumb = checkNotNull(pictures.cached("large"))
    assertEquals(ImagePrep.THUMB_EDGE, thumb.width)
    assertEquals(ImagePrep.THUMB_EDGE / 2, thumb.height)
  }

  @Test
  fun aPhotoRemovedOnAnotherDeviceLeavesAndTheOneThatMovesUpShowsItself() {
    hostFiles += mapOf("t-a" to red, "t-b" to blue)
    val b = chip("t-b", "b")
    show(chip("t-a", "a"), b)
    waitFor("a", Color.RED)
    waitFor("b", Color.BLUE)
    compose.runOnIdle { chips = listOf(b) }
    compose.waitForIdle()
    assertEquals(Color.BLUE, drawn("b"))
  }

  @Test
  fun aPhotoStaysOnScreenAndInTheViewerWhileItsMessageLandsAndTheScreenIsMadeAgainAndTheViewerClosesWhenItIsRemoved() {
    hostFiles += mapOf("local-a" to red, "local-b" to blue)
    show(chip("local-a", "a", 0), chip("local-b", "b", 1))
    waitFor("a", Color.RED)
    waitFor("b", Color.BLUE)
    hold = CompletableDeferred()
    compose.onNode(hasContentDescription("a")).performClick()
    compose.waitForIdle()
    compose.runOnIdle { chips = listOf(chip("t-a", "a", 0), chip("t-b", "b", 1)) }
    compose.waitForIdle()
    assertEquals(Color.RED, drawn("a"))
    compose.onNode(hasContentDescription("Close")).assertExists()
    restoration.emulateSavedInstanceStateRestore()
    compose.onNode(hasContentDescription("Close")).assertExists()
    compose.runOnIdle { chips = chips.drop(1) }
    compose.waitForIdle()
    compose.onNode(hasContentDescription("Close")).assertDoesNotExist()
    assertEquals(Color.BLUE, drawn("b"))
    assertEquals(listOf("local-a", "local-b", "local-a", "t-a"), asks)
  }

  @Test
  fun aFileThatCannotBeDecodedIsReplacedOnATapAndNeverByScrollingBackToIt() {
    hostFiles["t-a"] = File.createTempFile("bad", ".png").apply {
      deleteOnExit()
      writeText("not a picture")
    }
    val broken = chip("t-a", "a")
    show(broken)
    compose.waitUntil(WAIT_MS) { asks.size == 1 }
    runBlocking(robolectricDecodesOneAtATime) {}
    for (shown in listOf(emptyList(), listOf(broken))) {
      compose.runOnIdle { chips = shown }
      compose.waitForIdle()
    }
    compose.waitUntil(WAIT_MS) { asks.size == 2 }
    runBlocking(robolectricDecodesOneAtATime) {}
    compose.waitForIdle()
    assertEquals(emptyList<String>(), replaced)
    compose.onNode(hasContentDescription("a")).performClick()
    waitFor("a", Color.BLUE)
  }

  private companion object {
    const val WAIT_MS = 10_000L
  }
}
