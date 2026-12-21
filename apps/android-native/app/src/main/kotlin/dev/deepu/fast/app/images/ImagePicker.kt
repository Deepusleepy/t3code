package dev.deepu.fast.app.images

import android.net.Uri
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.Composable
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.platform.LocalContext
import dev.deepu.fast.core.attach.ImageRules
import dev.deepu.fast.core.attach.PreparedImage
import kotlinx.coroutines.launch

/** Opens the system photo picker, which needs no storage permission, and hands each picked image on once it is ready to send. */
@Composable
fun rememberImagePicker(onReady: (PreparedImage) -> Unit): () -> Unit {
  val pictures = LocalPictures.current
  val context = LocalContext.current
  val scope = rememberCoroutineScope()
  val ready = rememberUpdatedState(onReady)
  val launcher =
    rememberLauncherForActivityResult(ActivityResultContracts.PickMultipleVisualMedia(ImageRules.MAX_PER_MESSAGE)) { uris: List<Uri> ->
      if (pictures == null || uris.isEmpty()) return@rememberLauncherForActivityResult
      scope.launch {
        var unusable = 0
        for (uri in uris) pictures.prepare(uri)?.let(ready.value) ?: unusable++
        if (unusable > 0) Toast.makeText(context, unusableWords(unusable), Toast.LENGTH_LONG).show()
      }
    }
  return { launcher.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly)) }
}

fun unusableWords(count: Int): String = if (count == 1) "One image could not be read or is over 10 MB." else "$count images could not be read or are over 10 MB."
