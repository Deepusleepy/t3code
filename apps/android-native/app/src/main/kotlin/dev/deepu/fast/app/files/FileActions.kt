package dev.deepu.fast.app.files

import android.content.ClipData
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.Settings
import android.webkit.MimeTypeMap
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import androidx.core.content.FileProvider
import dev.deepu.fast.core.files.FileContent
import java.io.File
import java.io.OutputStream
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

internal fun safeName(name: String): String {
  val leaf = name.substringAfterLast('/').substringAfterLast('\\')
    .filter { it.isLetterOrDigit() || it in " ._()-" }.trim(' ', '.')
  return leaf.takeLast(80).trimStart(' ', '.').ifEmpty { "document" }
}

internal fun mimeOfFile(name: String): String {
  val extension = name.substringAfterLast('.', "").lowercase()
  return when (extension) {
    "csv" -> "text/csv"
    "tsv" -> "text/tab-separated-values"
    "svg" -> "image/svg+xml"
    "epub" -> "application/epub+zip"
    "kt", "ts", "tsx", "py", "rs", "js", "md" -> "text/plain"
    else -> MimeTypeMap.getSingleton().getMimeTypeFromExtension(extension) ?: "application/octet-stream"
  }
}

internal fun sharedDirectory(context: Context, purpose: String): File {
  val boot = Settings.Global.getInt(context.contentResolver, Settings.Global.BOOT_COUNT, 0)
  val shared = File(context.cacheDir, "shared")
  shared.listFiles()?.forEach { if (it.name != boot.toString() && it.isDirectory) it.deleteRecursively() }
  val root = shared.resolve("$boot/$purpose")
  val cutoff = System.currentTimeMillis() - 24 * 60 * 60 * 1000L
  root.listFiles()?.forEach { if (it.lastModified() < cutoff) it.deleteRecursively() }
  return root.resolve(UUID.randomUUID().toString()).also { check(it.mkdirs()) }
}

internal fun sharedUri(context: Context, file: File): Uri {
  val authority = "${context.packageName}.shared"
  val provider = context.contentResolver.acquireContentProviderClient(authority)
    ?: throw java.io.IOException("Sharing is unavailable")
  return provider.use { FileProvider.getUriForFile(context, authority, file) }
}

internal val FileContent.complete get() = this !is FileContent.Text || !partial

private fun FileContent.writeTo(output: OutputStream) {
  require(complete)
  when (this) {
    is FileContent.Text -> output.bufferedWriter().use { it.write(source.text) }
    is FileContent.Picture -> File(file).inputStream().use { it.copyTo(output) }
    is FileContent.Document -> File(file).inputStream().use { it.copyTo(output) }
  }
}

internal suspend fun launchExternal(context: Context, source: FileContent, name: String, mime: String, share: Boolean) = withContext(Dispatchers.IO) {
  require(source.complete)
  val target = sharedDirectory(context, "exports").resolve(safeName(name))
  var launched = false
  try {
    target.outputStream().use { source.writeTo(it) }
    val uri = sharedUri(context, target)
    val intent = if (share) Intent(Intent.ACTION_SEND).setType(mime).putExtra(Intent.EXTRA_STREAM, uri)
      else Intent(Intent.ACTION_VIEW).setDataAndType(uri, mime)
    intent.clipData = ClipData.newRawUri(null, uri)
    intent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
    withContext(Dispatchers.Main.immediate) {
      context.startActivity(if (share) Intent.createChooser(intent, null) else intent)
      launched = true
    }
  } finally {
    if (!launched) target.parentFile?.deleteRecursively()
  }
}

internal class FileActions(val open: () -> Unit, val share: () -> Unit, val save: () -> Unit)

@Composable
internal fun rememberFileActions(name: String, source: FileContent?, mime: String = mimeOfFile(name)): FileActions {
  val context = LocalContext.current
  val scope = rememberCoroutineScope()
  var busy by remember { mutableStateOf(false) }
  fun runAction(action: suspend () -> Unit) {
    if (busy) return
    busy = true
    scope.launch(Dispatchers.Main.immediate) {
      try {
        action()
      } catch (cancelled: CancellationException) {
        throw cancelled
      } catch (_: android.content.ActivityNotFoundException) {
        tell(context, "No app is available for this file.")
      } catch (_: Exception) {
        tell(context, "Could not open or copy this file.")
      } finally {
        busy = false
      }
    }
  }
  var saving by rememberSaveable { mutableStateOf<String?>(null) }
  val save = rememberLauncherForActivityResult(remember(mime) { ActivityResultContracts.CreateDocument(mime) }) { uri ->
    val snapshot = saving?.let(::File) ?: return@rememberLauncherForActivityResult
    saving = null
    runAction {
      withContext(Dispatchers.IO) {
        try {
          if (uri != null) {
            require(uri.scheme == "content")
            snapshot.inputStream().use { input ->
              checkNotNull(context.contentResolver.openOutputStream(uri, "wt")).use { input.copyTo(it) }
            }
          }
        } finally {
          snapshot.delete()
          snapshot.parentFile?.delete()
        }
      }
      if (uri != null) tell(context, "File saved.")
    }
  }
  fun launch(share: Boolean) = runAction {
    launchExternal(context, checkNotNull(source), name, mime, share)
  }
  return FileActions({ launch(false) }, { launch(true) }, {
    runAction {
      if (source?.complete != true) return@runAction
      if (saving != null) return@runAction
      val snapshot = withContext(Dispatchers.IO) {
        val file = sharedDirectory(context, "saves").resolve(safeName(name))
        try {
          file.outputStream().use { source.writeTo(it) }
          file
        } catch (failure: Exception) {
          file.delete()
          throw failure
        }
      }
      saving = snapshot.path
      try {
        save.launch(snapshot.name)
      } catch (failure: Exception) {
        saving = null
        withContext(Dispatchers.IO) { snapshot.delete() }
        throw failure
      }
    }
  })
}
