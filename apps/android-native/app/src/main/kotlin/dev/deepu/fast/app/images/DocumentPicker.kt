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

internal suspend fun copyDocument(input: InputStream, target: File, limit: Long, declared: Long?): Long? {
  val expected = declared?.takeIf { it > 0 }
  if (expected != null && expected > limit) return null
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
    if (total == 0L || expected != null && total != expected) return null
    kept = true
    return total
  } finally {
    if (!kept) target.delete()
  }
}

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
    val columns = arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE)
    val (name, declared) = resolver.query(uri, columns, null, null, null)?.use { cursor ->
      if (!cursor.moveToFirst()) return@withContext null
      val size = cursor.getColumnIndex(OpenableColumns.SIZE)
      val raw = cursor.getString(cursor.getColumnIndexOrThrow(OpenableColumns.DISPLAY_NAME)) ?: return@withContext null
      safeName(raw) to if (size < 0 || cursor.isNull(size)) null else cursor.getLong(size).takeIf { it > 0 }
    } ?: return@withContext null
    val mime = resolver.getType(uri)?.substringBefore(";")?.trim()?.lowercase()?.takeUnless { it.isEmpty() || it == "application/octet-stream" } ?: mimeOfFile(name)
    val dir = imageDir(context.applicationContext as Application)
    if (mime.startsWith("image/")) {
      if (declared != null && declared !in 1..AttachmentLimits.MAX_FILE_BYTES) return@withContext null
      return@withContext (ImagePrep(resolver, dir).prepare(uri) as? ImagePrep.Result.Ready)?.image
    }
    if (!limits.acceptsFile(name, mime, declared ?: 1L)) return@withContext null
    dir.mkdirs()
    val target = File(dir, UUID.randomUUID().toString())
    val size = resolver.openInputStream(uri)?.use { copyDocument(it, target, limit, declared) } ?: return@withContext null
    PreparedImage(target.path, target.path, name, mime, size, 0, 0)
  }

@Composable
fun rememberDocumentPicker(
  room: Int,
  limits: AttachmentLimits?,
  onResult: () -> Unit = {},
  onConsumed: () -> Unit = {},
  onPicked: (List<ImageSource>) -> Deferred<Intake>,
): (() -> Unit)? {
  val context = LocalContext.current.applicationContext
  var pending by rememberSaveable { mutableStateOf<ArrayList<Uri>?>(null) }
  val launcher = rememberLauncherForActivityResult(remember { ActivityResultContracts.OpenMultipleDocuments() }) { result ->
    if (result.isNotEmpty()) {
      pending = ArrayList(result.take(ImageRules.MAX_PER_MESSAGE + 1))
      onResult()
    }
  }
  LaunchedEffect(pending, limits) {
    val result = pending ?: return@LaunchedEffect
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
      launcher.launch(arrayOf("*/*"))
    } catch (_: RuntimeException) {
      tell(context, "Could not open the file picker.")
    }
  }
}
