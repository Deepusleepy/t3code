package dev.deepu.fast.app.images

import org.robolectric.annotation.GraphicsMode
import android.Manifest
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.isEnabled
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import dev.deepu.fast.app.AppRig
import dev.deepu.fast.app.FastAppRoot
import dev.deepu.fast.app.LaunchRequest
import dev.deepu.fast.app.newthread.Shares
import dev.deepu.fast.app.pair.Pairings
import dev.deepu.fast.app.ui.UserBubble
import dev.deepu.fast.core.EnvironmentId
import dev.deepu.fast.core.MessageId
import dev.deepu.fast.core.attach.ImageFile
import dev.deepu.fast.core.attach.ImageRef
import dev.deepu.fast.core.fakehost.Reply
import dev.deepu.fast.core.present.AttachmentChip
import dev.deepu.fast.core.present.Delivery
import dev.deepu.fast.core.present.UserMessageRow
import dev.deepu.fast.core.runtime.T3Core
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.serialization.json.Json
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

  @get:Rule val rig = AppRig(compose)

  @Test
  @GraphicsMode(GraphicsMode.Mode.NATIVE)
  fun threadAndNewDraftOfferTheHostsAttachmentChoices() {
    val ref = rig.pair("Fix scroll jump")
    val config = rig.world.config().toString().replace(""""attachmentUploads":true""", """"attachmentUploads":true,"fileAttachments":{"maxUploadBytes":1048576}""")
    rig.host.onCall("server.getConfig") { Reply.Success(Json.parseToJsonElement(config)) }
    val launches = MutableStateFlow(LaunchRequest(1, thread = ref))
    val pictures = Pictures(rig.core, null, compose.activity, 1024)
    compose.setContent {
      val scope = rememberCoroutineScope()
      CompositionLocalProvider(LocalPictures provides pictures) {
        FastAppRoot(rig.core, remember { Pairings(rig.core, scope) }, remember { Shares(rig.core, { pictures }, scope) }, mutableIntStateOf(0), launches)
      }
    }
    rig.waitFor("Fix scroll jump")
    compose.onNodeWithContentDescription("Attach").performClick()
    rig.waitFor("Files")
    compose.onNodeWithText("Camera").assertExists()
    compose.onNodeWithText("Photos").assertExists()
    compose.onNodeWithText("Cancel").performClick()
    launches.value = LaunchRequest(2, newChat = true)
    compose.onNodeWithContentDescription("Add or change options").performClick()
    compose.onNodeWithText("Photos").assertExists()
    compose.onNodeWithText("Camera").assertExists()
    compose.onNodeWithText("Attach").assertDoesNotExist()
    rig.waitFor("Files")
  }

  @Test
  fun oneDocumentChipPerAttachmentOpensTheCachedPreviewOnDemand() {
    val ref = rig.pair()
    val file = File(compose.activity.cacheDir, "menu.csv").apply { writeText("Tea,2") }
    val cached = object : T3Core by rig.core {
      override suspend fun imageFile(environment: EnvironmentId, ref: ImageRef) = ImageFile(file.path, null)
    }
    val pictures = Pictures(cached, null, compose.activity, 1024)
    val docs = listOf(AttachmentChip("host", "menu.csv", "text/csv", false, 5),
      AttachmentChip("local-pending", "notes.txt", "text/plain", true, 8))
    val row = UserMessageRow("m", null, MessageId("m"), "", docs, 0, Delivery.Sent)
    compose.setContent {
      FastThemeProvider {
        CompositionLocalProvider(LocalPictures provides pictures, LocalImageHost provides ref.environmentId) {
          UserBubble(row, null, false, false, {}, {}, {}, { Modifier })
        }
      }
    }
    for (doc in docs) compose.onAllNodes(hasText(doc.name)).assertCountEquals(1)
    compose.onNodeWithText("menu.csv").performClick()
    rig.waitFor("Tea")
    for (action in listOf("Share", "Save", "Open externally")) compose.onNodeWithText(action).assertExists()
  }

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
  @GraphicsMode(GraphicsMode.Mode.NATIVE)
  fun restoredPhotoWaitsForTheDraftAndIsDeliveredOnlyOnce() {
    val ref = rig.pair()
    val pictures = Pictures(rig.core, null, compose.activity, 1024)
    val restore = StateRestorationTester(compose)
    var ready by mutableStateOf(true)
    var picker: AttachmentPicker? = null
    val delivered = mutableListOf<ImageSource>()
    restore.setContent {
      FastThemeProvider {
        CompositionLocalProvider(LocalPictures provides pictures) {
          picker = rememberAttachmentPicker(rig.core, ref.environmentId, ref.threadId.value, 1, ready) {
            delivered.addAll(it)
            CompletableDeferred(Intake.CLEARED)
          }
        }
      }
    }
    compose.runOnIdle { checkNotNull(picker?.open).invoke() }
    rig.waitFor { compose.onAllNodes(hasText("Photos") and isEnabled()).fetchSemanticsNodes().isNotEmpty() }
    compose.onNodeWithText("Photos").performClick()
    rig.waitFor { shadowOf(compose.activity).peekNextStartedActivityForResult() != null }
    val request = shadowOf(compose.activity).nextStartedActivityForResult
    ready = false
    restore.emulateSavedInstanceStateRestore()
    compose.runOnIdle {
      val result = Intent().setData(Uri.parse("content://photos/picture"))
      assertTrue(compose.activity.activityResultRegistry.dispatchResult(request.requestCode, Activity.RESULT_OK, result))
    }
    restore.emulateSavedInstanceStateRestore()
    compose.runOnIdle {
      assertTrue(delivered.isEmpty())
      assertTrue(checkNotNull(picker).preparing)
      ready = true
    }
    rig.waitFor { delivered.isNotEmpty() }
    restore.emulateSavedInstanceStateRestore()
    compose.runOnIdle { assertEquals(1, delivered.size) }
  }

  @Test
  fun aRestoredDocumentWaitsForLimitsAndUsesTheProvidersActualBytesAndBaseMime() {
    val uri = Uri.parse("content://documents/menu")
    val provider = object : ContentProvider() {
      override fun onCreate() = true
      override fun getType(uri: Uri) = " Text/CSV ; charset=utf-8"
      override fun query(uri: Uri, projection: Array<out String>?, selection: String?, args: Array<out String>?, order: String?) =
        if (uri.lastPathSegment == "revoked") throw SecurityException("revoked")
        else MatrixCursor(arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE)).apply { addRow(arrayOf<Any>("menu.csv", -1L)) }
      override fun insert(uri: Uri, values: ContentValues?) = error("read only")
      override fun update(uri: Uri, values: ContentValues?, selection: String?, args: Array<out String>?) = error("read only")
      override fun delete(uri: Uri, selection: String?, args: Array<out String>?) = error("read only")
    }
    ShadowContentResolver.registerProviderInternal("documents", provider)
    val revoked = documentSource(compose.activity, Uri.parse("content://documents/revoked"), AttachmentLimits(true, 100))
    assertNull(runBlocking { revoked.prepare() })
    val notice = checkNotNull(intakeWords(Intake(0, 0, 0, 1)))
    assertTrue("attachment" in notice)
    assertFalse("10 MB" in notice)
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
  @GraphicsMode(GraphicsMode.Mode.NATIVE)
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
    compose.onNode(hasText("Files")).assertIsNotEnabled()
    compose.onNode(hasText("Photos")).performClick()
    compose.runOnIdle { assertTrue(picked && closed) }
  }
}
