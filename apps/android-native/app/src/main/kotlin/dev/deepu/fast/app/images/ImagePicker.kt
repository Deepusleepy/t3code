package dev.deepu.fast.app.images

import android.net.Uri
import android.os.Build
import android.os.ext.SdkExtensions
import android.provider.MediaStore
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState

/**
 * Opens the system photo picker, which needs no storage permission, for at most [room] images, and hands what was picked to
 * [onPicked]. Null when there is no room. Register it where it stays composed while the picker is open, so the answer is not lost.
 */
@Composable
fun rememberImagePicker(room: Int, onPicked: (List<Uri>) -> Unit): (() -> Unit)? = rememberImagePicker(room, false, onPicked)

@Composable
internal fun rememberImagePicker(room: Int, video: Boolean, onPicked: (List<Uri>) -> Unit): (() -> Unit)? {
  val picked = rememberUpdatedState(onPicked)
  val one = rememberLauncherForActivityResult(ActivityResultContracts.PickVisualMedia()) { uri: Uri? -> if (uri != null) picked.value(listOf(uri)) }
  val maximum = remember {
    if (Build.VERSION.SDK_INT >= 33 || SdkExtensions.getExtensionVersion(Build.VERSION_CODES.R) >= 2)
      MediaStore.getPickImagesMaxLimit().coerceAtLeast(2)
    else Int.MAX_VALUE
  }
  val many = rememberLauncherForActivityResult(remember(room) { ActivityResultContracts.PickMultipleVisualMedia(room.coerceIn(2, maximum)) }) { uris: List<Uri> ->
    if (uris.isNotEmpty()) picked.value(uris)
  }
  val request = remember(video) { PickVisualMediaRequest(if (video) ActivityResultContracts.PickVisualMedia.ImageAndVideo else ActivityResultContracts.PickVisualMedia.ImageOnly) }
  return when {
    room <= 0 -> null
    room == 1 -> { { one.launch(request) } }
    else -> { { many.launch(request) } }
  }
}
