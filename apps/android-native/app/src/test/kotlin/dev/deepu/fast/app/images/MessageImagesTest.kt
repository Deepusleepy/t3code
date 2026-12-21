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
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onFirst
import androidx.compose.ui.test.performClick
import androidx.core.graphics.createBitmap
import androidx.core.graphics.get
import dev.deepu.fast.app.theme.FastThemeProvider
import dev.deepu.fast.core.EnvironmentId
import dev.deepu.fast.core.attach.ImageFile
import dev.deepu.fast.core.attach.ImageRef
import dev.deepu.fast.core.present.AttachmentChip
import dev.deepu.fast.core.runtime.EnvironmentModel
import dev.deepu.fast.core.runtime.T3Core
import java.io.File
import java.lang.reflect.Proxy
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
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
  private var hold: CompletableDeferred<Unit>? = null

  private inner class Host(unused: T3Core) : T3Core by unused {
    override val environments = MutableStateFlow(emptyList<EnvironmentModel>())

    override suspend fun imageFile(environment: EnvironmentId, ref: ImageRef): ImageFile? {
      asks += ref.attachmentId
      hold?.await()
      return hostFiles[ref.attachmentId]?.let { ImageFile(it.path, null) }
    }

    override suspend fun imageUnreadable(environment: EnvironmentId, ref: ImageRef) {
      hostFiles[ref.attachmentId] = blue
    }
  }

  private val robolectricDecodesOneAtATime = Dispatchers.IO.limitedParallelism(1)

  private var chips by mutableStateOf(emptyList<AttachmentChip>())

  private fun show(vararg shown: AttachmentChip) {
    chips = shown.toList()
    val unused = Proxy.newProxyInstance(javaClass.classLoader, arrayOf(T3Core::class.java)) { _, method, _ -> error("${method.name} is not used here") } as T3Core
    val pictures = Pictures(Host(unused), null, compose.activity, 8 * 1024 * 1024, robolectricDecodesOneAtATime)
    compose.setContent {
      FastThemeProvider {
        CompositionLocalProvider(LocalPictures provides pictures, LocalImageHost provides EnvironmentId("host")) { MessageImages("m1", chips) }
      }
    }
  }

  private fun chip(id: String, name: String, size: Long) = AttachmentChip(id, name, "image/png", isImage = true, sizeBytes = size)

  private fun photo(color: Int): File =
    File.createTempFile("photo", ".png").apply {
      deleteOnExit()
      outputStream().use { out -> createBitmap(64, 64).apply { eraseColor(color) }.compress(Bitmap.CompressFormat.PNG, 100, out) }
    }

  private fun drawn(name: String): Int {
    val at = compose.onAllNodes(hasContentDescription(name)).onFirst().fetchSemanticsNode().boundsInWindow.center
    return compose.runOnIdle {
      val window = compose.activity.window.decorView
      createBitmap(window.width, window.height).also { window.draw(Canvas(it)) }[at.x.toInt(), at.y.toInt()]
    }
  }

  private fun waitFor(name: String, color: Int) = compose.waitUntil(WAIT_MS) { drawn(name) == color }

  @Test
  fun aPhotoRemovedOnAnotherDeviceLeavesAndTheOneThatMovesUpShowsItself() {
    hostFiles += mapOf("t-a" to red, "t-b" to blue)
    val b = chip("t-b", "b", 200)
    show(chip("t-a", "a", 100), b)
    waitFor("a", Color.RED)
    waitFor("b", Color.BLUE)
    compose.runOnIdle { chips = listOf(b) }
    compose.waitForIdle()
    assertEquals(Color.BLUE, drawn("b"))
  }

  @Test
  fun aPhotoStaysOnScreenAndInTheViewerWhileItsMessageLandsAndTheViewerClosesWhenItIsRemoved() {
    hostFiles += mapOf("local-a" to red, "local-b" to blue)
    show(chip("local-a", "a", 100), chip("local-b", "b", 200))
    waitFor("a", Color.RED)
    waitFor("b", Color.BLUE)
    hold = CompletableDeferred()
    compose.onNode(hasContentDescription("a")).performClick()
    compose.waitForIdle()
    compose.runOnIdle { chips = listOf(chip("t-a", "a", 100), chip("t-b", "b", 200)) }
    compose.waitForIdle()
    assertEquals(Color.RED, drawn("a"))
    compose.onNode(hasContentDescription("Close")).assertExists()
    compose.runOnIdle { chips = chips.drop(1) }
    compose.waitForIdle()
    compose.onNode(hasContentDescription("Close")).assertDoesNotExist()
    assertEquals(Color.BLUE, drawn("b"))
    assertEquals(listOf("local-a", "local-b", "local-a"), asks)
  }

  @Test
  fun aFileThatCannotBeDecodedIsFetchedAgainOnATap() {
    hostFiles["t-a"] = File.createTempFile("bad", ".png").apply {
      deleteOnExit()
      writeText("not a picture")
    }
    show(chip("t-a", "a", 100))
    compose.waitUntil(WAIT_MS) { hostFiles["t-a"] === blue }
    compose.waitForIdle()
    compose.onNode(hasContentDescription("a")).performClick()
    waitFor("a", Color.BLUE)
  }

  private companion object {
    const val WAIT_MS = 10_000L
  }
}
