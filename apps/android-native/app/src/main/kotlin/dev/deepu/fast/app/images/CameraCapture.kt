package dev.deepu.fast.app.images

import android.Manifest
import android.content.Intent
import android.provider.Settings
import androidx.activity.compose.LocalActivity
import android.app.Application
import android.content.Context
import android.content.pm.PackageManager
import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import dev.deepu.fast.app.files.sharedDirectory
import dev.deepu.fast.app.files.sharedUri
import dev.deepu.fast.app.files.tell
import dev.deepu.fast.core.attach.AttachmentLimits
import dev.deepu.fast.core.attach.ImageSource
import dev.deepu.fast.core.attach.Intake
import java.io.File
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

internal fun cameraAllowed(context: Context) =
  context.checkSelfPermission(Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED

internal fun newCapture(context: Context): Pair<File, Uri> {
  val file = sharedDirectory(context, "captures").resolve("photo.jpg")
  try {
    check(file.createNewFile())
    return file to sharedUri(context, file)
  } catch (failure: Exception) {
    file.parentFile?.deleteRecursively()
    throw failure
  }
}

private suspend fun discardCapture(file: File) = withContext(NonCancellable + Dispatchers.IO) {
  file.delete()
  file.parentFile?.delete()
}

@Composable
fun rememberCameraCapture(
  room: Int,
  limits: AttachmentLimits?,
  onResult: () -> Unit = {},
  onConsumed: () -> Unit = {},
  destination: List<String> = emptyList(),
  onPicked: (List<ImageSource>) -> Deferred<Intake>,
): (() -> Unit)? {
  val app = LocalContext.current.applicationContext as Application
  val scope = rememberCoroutineScope()
  val activity = LocalActivity.current
  var needsSettings by rememberSaveable { mutableStateOf(false) }
  var launchedFor by rememberSaveable { mutableStateOf<ArrayList<String>?>(null) }
  var pending by rememberSaveable { mutableStateOf<String?>(null) }
  var captured by rememberSaveable { mutableStateOf(false) }
  val capture = rememberLauncherForActivityResult(remember { ActivityResultContracts.TakePicture() }) { taken ->
    val file = pending?.let(::File) ?: return@rememberLauncherForActivityResult
    if (taken) {
      captured = true
      onResult()
    } else {
      pending = null
      scope.launch { discardCapture(file) }
    }
  }
  LaunchedEffect(captured, limits, destination) {
    if (!captured || limits == null && launchedFor == destination) return@LaunchedEffect
    val file = pending?.let(::File) ?: return@LaunchedEffect
    captured = false
    pending = null
    onConsumed()
    try {
      if (launchedFor != destination) tell(app, "The destination changed. Take the photo again.")
      else if (room > 0 && limits?.images == true) {
        val intake = onPicked(listOf(ImageSource {
          withContext(Dispatchers.IO) {
            if (file.length() !in 1..AttachmentLimits.MAX_FILE_BYTES) return@withContext null
            val result = app.attachmentPrep().prepare(sharedUri(app, file))
            (result as? ImagePrep.Result.Ready)?.image
          }
        }))
        withContext(NonCancellable) { intake.join() }
      } else tell(app, "This message no longer accepts photos.")
    } finally {
      discardCapture(file)
    }
  }
  fun start() {
    if (room <= 0 || limits?.images != true || pending != null) return
    scope.launch(Dispatchers.Main.immediate) {
      var temp: File? = null
      try {
        val uri = withContext(Dispatchers.IO) {
          newCapture(app).let { (file, uri) -> temp = file; uri }
        }
        pending = temp?.path
        capture.launch(uri)
        temp = null
      } catch (cancelled: CancellationException) {
        throw cancelled
      } catch (_: Exception) {
        pending = null
        tell(app, "Could not open the camera.")
      } finally {
        temp?.let { discardCapture(it) }
      }
    }
  }
  val permission = rememberLauncherForActivityResult(remember { ActivityResultContracts.RequestPermission() }) { allowed ->
    needsSettings = !allowed && activity?.shouldShowRequestPermissionRationale(Manifest.permission.CAMERA) == false
    when {
      allowed && cameraAllowed(app) && launchedFor == destination -> start()
      needsSettings -> tell(app, "Tap Camera again to allow camera access in Android settings.")
      else -> tell(app, "Camera permission is required to take a photo.")
    }
  }
  if (room <= 0 || limits?.images != true || pending != null) return null
  return {
    try {
      launchedFor = ArrayList(destination)
      when {
        cameraAllowed(app) -> start()
        needsSettings && activity != null -> activity.startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:" + app.packageName)))
        else -> permission.launch(Manifest.permission.CAMERA)
      }
    } catch (_: RuntimeException) {
      tell(app, "Could not request camera permission.")
    }
  }
}
