package dev.deepu.fast.app.images

import android.Manifest
import android.app.Activity
import android.content.ContentProvider
import android.content.ContentValues
import android.content.Intent
import android.database.MatrixCursor
import android.net.Uri
import android.provider.OpenableColumns
import androidx.activity.ComponentActivity
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.StateRestorationTester
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.performClick
import androidx.core.content.FileProvider
import dev.deepu.fast.app.theme.FastThemeProvider
import dev.deepu.fast.core.attach.AttachmentLimits
import dev.deepu.fast.core.attach.ImageSource
import dev.deepu.fast.core.attach.Intake
import java.io.File
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowContentResolver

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
    assertEquals(5L, copyDocument(bytes.inputStream(), target, 5, -1))
    target.delete()
    assertNull(copyDocument(bytes.inputStream(), target, 4, 0))
    assertNull(copyDocument(bytes.inputStream(), target, 4, null))
    assertNull(copyDocument(bytes.inputStream(), target, 8, 2))
    assertNull(copyDocument(bytes.inputStream(), target, 8, 9))
    assertNull(copyDocument(ByteArray(0).inputStream(), target, 8, null))
    assertFalse(target.exists())
    val source = documentSource(compose.activity, Uri.fromFile(target), AttachmentLimits(true, 20))
    assertNull(source.prepare())
  }

  @Test
  fun aRestoredDocumentWaitsForLimitsAndUsesTheProvidersActualBytesAndBaseMime() {
    val uri = Uri.parse("content://documents/menu")
    val provider = object : ContentProvider() {
      override fun onCreate() = true
      override fun getType(uri: Uri) = " Text/CSV ; charset=utf-8"
      override fun query(uri: Uri, projection: Array<out String>?, selection: String?, args: Array<out String>?, order: String?) =
        MatrixCursor(arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE)).apply { addRow(arrayOf<Any>("menu.csv", -1L)) }
      override fun insert(uri: Uri, values: ContentValues?) = error("read only")
      override fun update(uri: Uri, values: ContentValues?, selection: String?, args: Array<out String>?) = error("read only")
      override fun delete(uri: Uri, selection: String?, args: Array<out String>?) = error("read only")
    }
    ShadowContentResolver.registerProviderInternal("documents", provider)
    shadowOf(compose.activity.contentResolver).registerInputStream(uri, "Tea,2".byteInputStream())
    val restoration = StateRestorationTester(compose)
    var limits by mutableStateOf<AttachmentLimits?>(AttachmentLimits(true, 100))
    var pick: (() -> Unit)? = null
    val delivered = mutableListOf<ImageSource>()
    restoration.setContent {
      pick = rememberDocumentPicker(1, limits) {
        delivered.addAll(it)
        CompletableDeferred(Intake.CLEARED)
      }
    }
    compose.runOnIdle { checkNotNull(pick).invoke() }
    val request = shadowOf(compose.activity).nextStartedActivityForResult
    limits = null
    restoration.emulateSavedInstanceStateRestore()
    compose.runOnIdle {
      assertTrue(compose.activity.activityResultRegistry.dispatchResult(request.requestCode, Activity.RESULT_OK, Intent().setData(uri)))
    }
    restoration.emulateSavedInstanceStateRestore()
    compose.runOnIdle {
      assertTrue(delivered.isEmpty())
      limits = AttachmentLimits(true, 5)
    }
    compose.waitForIdle()
    val file = checkNotNull(runBlocking { delivered.single().prepare() })
    assertEquals("text/csv", file.mimeType)
    assertEquals(5L, file.sizeBytes)
    assertEquals("Tea,2", File(file.path).readText())
  }

  @Test
  fun aRestoredCaptureSurvivesUntilCapabilitiesAndIntakeBothFinish() {
    Robolectric.setupContentProvider(FileProvider::class.java)
    val app = compose.activity.application
    shadowOf(app).grantPermissions(Manifest.permission.CAMERA)
    val restoration = StateRestorationTester(compose)
    var limits by mutableStateOf<AttachmentLimits?>(AttachmentLimits(true, null))
    var capture: (() -> Unit)? = null
    var deliveries = 0
    val intake = CompletableDeferred<Intake>()
    restoration.setContent {
      capture = rememberCameraCapture(1, limits) {
        deliveries += it.size
        intake
      }
    }
    compose.runOnIdle { checkNotNull(capture).invoke() }
    val activity = shadowOf(compose.activity)
    compose.waitUntil(10000) { compose.runOnIdle { activity.peekNextStartedActivityForResult() != null } }
    val request = activity.nextStartedActivityForResult
    val photo = app.cacheDir.resolve("shared").walk().single { it.name == "photo.jpg" }
    photo.writeText("capture")
    limits = null
    restoration.emulateSavedInstanceStateRestore()
    compose.runOnIdle {
      assertTrue(compose.activity.activityResultRegistry.dispatchResult(request.requestCode, Activity.RESULT_OK, null))
    }
    restoration.emulateSavedInstanceStateRestore()
    compose.runOnIdle {
      assertEquals(0, deliveries)
      assertEquals("capture", photo.readText())
      limits = AttachmentLimits(true, null)
    }
    compose.runOnIdle {
      assertEquals(1, deliveries)
      assertTrue(photo.exists())
      intake.complete(Intake.CLEARED)
    }
    compose.waitUntil(10000) { compose.runOnIdle { !photo.exists() } }
  }

  @Test
  fun captureNeedsPermissionAndWritesOnlyToAnIsolatedProviderUri() {
    Robolectric.setupContentProvider(FileProvider::class.java)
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
