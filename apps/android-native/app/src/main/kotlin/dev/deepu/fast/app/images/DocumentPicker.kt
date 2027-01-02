package dev.deepu.fast.app.images

import android.app.Application
import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import dev.deepu.fast.app.files.mimeOfFile
import dev.deepu.fast.app.files.safeName
import dev.deepu.fast.app.files.tell
import dev.deepu.fast.app.imageDir
import dev.deepu.fast.app.theme.ChatOption
import dev.deepu.fast.app.theme.DevicePreferences
import dev.deepu.fast.core.attach.AttachmentLimits
import dev.deepu.fast.core.attach.DocumentSource
import dev.deepu.fast.core.attach.ImageRules
import dev.deepu.fast.core.attach.ImageSource
import dev.deepu.fast.core.attach.Intake
import dev.deepu.fast.core.attach.PreparedImage
import android.system.ErrnoException
import android.system.OsConstants
import java.io.File
import kotlinx.coroutines.CancellationException
import java.io.InputStream
import java.util.UUID
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext

internal suspend fun copyDocument(input: InputStream, target: File, limit: Long): Long? {
  var kept = false
  try {
    var total = 0L
    target.outputStream().use { output ->
      val buffer = ByteArray(64 * 1024)
      while (true) {
        currentCoroutineContext().ensureActive()
        val n = input.read(buffer, 0, minOf(buffer.size.toLong(), limit - total + 1).toInt())
        if (n < 0) break
        total += n
        if (n == 0 || total > limit) return null
        output.write(buffer, 0, n)
      }
    }
    if (total == 0L) return null
    kept = true
    return total
  } finally {
    if (!kept) target.delete()
  }
}

internal fun Application.attachmentPrep() = ImagePrep(contentResolver, imageDir(this), resize = {
  ChatOption.Resize in DevicePreferences.get(this).appearance.personalization.state.value.chat
})

internal fun documentSource(context: Context, uri: Uri, limits: AttachmentLimits) = DocumentSource(limits) {
  try {
    readDocument(context, uri, limits)
  } catch (cancelled: CancellationException) {
    throw cancelled
  } catch (failure: Exception) {
    if (generateSequence<Throwable>(failure) { it.cause }.any { it is ErrnoException && it.errno == OsConstants.ENOSPC }) throw failure
    null
  }
}

private suspend fun readDocument(context: Context, uri: Uri, limits: AttachmentLimits): PreparedImage? =
  withContext(Dispatchers.IO) {
    val limit = limits.fileBytes ?: return@withContext null
    if (uri.scheme != "content" || uri.authority.isNullOrBlank() || uri.authority == "${context.packageName}.shared") return@withContext null
    val resolver = context.contentResolver
    val displayName = resolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { cursor ->
      val index = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
      if (index >= 0 && cursor.moveToFirst()) cursor.getString(index) else null
    }
    val name = safeName(displayName?.takeIf { it.isNotBlank() } ?: uri.lastPathSegment.orEmpty())
    val mime = resolver.getType(uri)?.substringBefore(";")?.trim()?.lowercase()?.takeUnless { it.isEmpty() || it == "application/octet-stream" } ?: mimeOfFile(name)
    val dir = imageDir(context.applicationContext as Application)
    if (mime.startsWith("image/")) {
      return@withContext ((context.applicationContext as Application).attachmentPrep().prepare(uri) as? ImagePrep.Result.Ready)?.image
    }
    if (!limits.acceptsFile(name, mime, 1L)) return@withContext null
    dir.mkdirs()
    val target = File(dir, UUID.randomUUID().toString())
    val size = resolver.openInputStream(uri)?.use { copyDocument(it, target, limit) } ?: return@withContext null
    PreparedImage(target.path, target.path, name, mime, size, 0, 0)
  }

@Composable
fun rememberDocumentPicker(
  room: Int,
  limits: AttachmentLimits?,
  onResult: () -> Unit = {},
  onConsumed: () -> Unit = {},
  destination: List<String> = emptyList(),
  onPicked: (List<ImageSource>) -> Deferred<Intake>,
): (() -> Unit)? {
  val context = LocalContext.current.applicationContext
  var launchedFor by rememberSaveable { mutableStateOf<ArrayList<String>?>(null) }
  var pending by rememberSaveable { mutableStateOf<ArrayList<Uri>?>(null) }
  val launcher = rememberLauncherForActivityResult(remember { ActivityResultContracts.OpenMultipleDocuments() }) { result ->
    if (result.isNotEmpty()) {
      pending = ArrayList(result.take(ImageRules.MAX_PER_MESSAGE + 1))
      onResult()
    }
  }
  LaunchedEffect(pending, limits, destination) {
    val result = pending ?: return@LaunchedEffect
    if (launchedFor != destination) {
      pending = null
      onConsumed()
      tell(context, "The destination changed. Pick the files again.")
      return@LaunchedEffect
    }
    if (limits == null) return@LaunchedEffect
    val available = room.coerceIn(0, ImageRules.MAX_PER_MESSAGE)
    if (limits.fileBytes == null || available == 0) tell(context, "Files cannot be added to this message.")
    else {
      if (result.size > available) tell(context, "Only the first $available items fit in this message.")
      onPicked(result.take(available).map { documentSource(context, it, limits) })
    }
    pending = null
    onConsumed()
  }
  if (room <= 0 || limits?.fileBytes == null || pending != null) return null
  return {
    try {
      launchedFor = ArrayList(destination)
      launcher.launch(arrayOf("*/*"))
    } catch (_: RuntimeException) {
      tell(context, "Could not open the file picker.")
    }
  }
}
