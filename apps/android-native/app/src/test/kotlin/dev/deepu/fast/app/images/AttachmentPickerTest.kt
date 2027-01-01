package dev.deepu.fast.app.images

import android.Manifest
import android.net.Uri
import androidx.activity.ComponentActivity
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.performClick
import dev.deepu.fast.app.theme.FastThemeProvider
import dev.deepu.fast.core.attach.AttachmentLimits
import java.io.File
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class AttachmentPickerTest {
  @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

  @Test
  fun streamsUnknownSizesAndRejectsLyingOrEmptyProvidersWithoutKeepingPartials() = runBlocking {
    val target = File(compose.activity.cacheDir, "picked")
    val bytes = "hello".encodeToByteArray()
    assertEquals(5L, copyDocument(bytes.inputStream(), target, 5, null))
    assertEquals("hello", target.readText())
    target.delete()
    assertNull(copyDocument(bytes.inputStream(), target, 4, null))
    assertNull(copyDocument(bytes.inputStream(), target, 8, 2))
    assertNull(copyDocument(bytes.inputStream(), target, 8, 9))
    assertNull(copyDocument(ByteArray(0).inputStream(), target, 8, null))
    assertFalse(target.exists())
    val source = documentSource(compose.activity, Uri.fromFile(target), AttachmentLimits(true, 20))
    assertNull(source.prepare())
  }

  @Test
  fun captureNeedsPermissionAndWritesOnlyToAnIsolatedProviderUri() {
    val app = compose.activity.application
    shadowOf(app).denyPermissions(Manifest.permission.CAMERA)
    assertFalse(cameraAllowed(app))
    shadowOf(app).grantPermissions(Manifest.permission.CAMERA)
    assertTrue(cameraAllowed(app))
    val (file, uri) = newCapture(app)
    assertEquals("content", uri.scheme)
    assertEquals("${app.packageName}.shared", uri.authority)
    assertEquals("photo.jpg", uri.lastPathSegment)
    assertTrue(file.canonicalPath.startsWith(File(app.cacheDir, "shared").canonicalPath + "/"))
    assertTrue(file.isFile && file.length() == 0L)
    assertTrue(newCapture(app).second != uri)
  }

  @Test
  fun pickerControlsAreDisabledAtCapacityAndWithoutFileSupport() {
    var closed = false
    var picked = false
    compose.setContent {
      FastThemeProvider {
        val imagesOnly = AttachmentLimits(true, null)
        assertNull(rememberDocumentPicker(1, imagesOnly) { error("Unavailable") })
        assertNull(rememberDocumentPicker(0, AttachmentLimits(true, 4096)) { error("Full") })
        assertNull(rememberCameraCapture(0, imagesOnly) { error("Full") })
        assertNull(rememberCameraCapture(1, AttachmentLimits.NONE) { error("Unsupported") })
        AttachmentActionSheet({ picked = true }, {}, null, { closed = true })
      }
    }
    compose.onNode(hasText("Files")).assertDoesNotExist()
    compose.onNode(hasText("Photos")).performClick()
    compose.runOnIdle { assertTrue(picked && closed) }
  }
}
