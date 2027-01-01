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
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import androidx.core.content.FileProvider
import java.io.File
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
  val root = File(context.cacheDir, "shared/$boot/$purpose")
  val cutoff = System.currentTimeMillis() - 24 * 60 * 60 * 1000L
  root.listFiles()?.forEach { if (it.lastModified() < cutoff) it.deleteRecursively() }
  return root.resolve(UUID.randomUUID().toString()).also { check(it.mkdirs()) }
}

internal fun sharedUri(context: Context, file: File): Uri =
  FileProvider.getUriForFile(context, "${context.packageName}.shared", file)

internal fun externalIntent(context: Context, source: File, name: String, mime: String, share: Boolean): Intent {
  val target = sharedDirectory(context, "exports").resolve(safeName(name))
  try {
    source.copyTo(target)
    val uri = sharedUri(context, target)
    val intent = if (share) Intent(Intent.ACTION_SEND).setType(mime).putExtra(Intent.EXTRA_STREAM, uri)
      else Intent(Intent.ACTION_VIEW).setDataAndType(uri, mime)
    intent.clipData = ClipData.newRawUri(null, uri)
    return intent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
  } catch (failure: Exception) {
    target.parentFile?.deleteRecursively()
    throw failure
  }
}

internal class FileActions(val open: () -> Unit, val share: () -> Unit, val save: () -> Unit)

@Composable
internal fun rememberFileActions(name: String, mime: String = mimeOfFile(name), source: suspend () -> File): FileActions {
  val context = LocalContext.current
  val scope = rememberCoroutineScope()
  var busy by remember { mutableStateOf(false) }
  fun runAction(action: suspend () -> Unit) {
    if (busy) return
    busy = true
    scope.launch {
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
  val save = rememberLauncherForActivityResult(remember(mime) { ActivityResultContracts.CreateDocument(mime) }) { uri ->
    if (uri != null) runAction {
      withContext(Dispatchers.IO) {
        require(uri.scheme == "content")
        source().inputStream().use { input ->
          checkNotNull(context.contentResolver.openOutputStream(uri, "wt")).use { output -> input.copyTo(output) }
        }
      }
      tell(context, "File saved.")
    }
  }
  fun launch(share: Boolean) = runAction {
    val intent = withContext(Dispatchers.IO) { externalIntent(context, source(), name, mime, share) }
    context.startActivity(if (share) Intent.createChooser(intent, null) else intent)
  }
  return FileActions({ launch(false) }, { launch(true) }, { runAction { save.launch(safeName(name)) } })
}
