package dev.deepu.fast.app.ui

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.os.PersistableBundle
import android.provider.Settings
import android.widget.Toast
import dev.deepu.fast.app.files.safeName
import dev.deepu.fast.app.files.sharedUri
import java.io.File
import java.io.IOException
import java.util.UUID
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** Android drops the app when one hand-off to another process nears a megabyte, two bytes a character. */
private const val COPY_CHARS = 400_000

/** A share carries its text twice, once as the message and once as a clip, and leaves room for whatever else is being handed over. */
private const val SHARE_CHARS = 100_000

/** Before Android 13 the same flag has no constant and only some keyboards read it. */
private const val IS_SENSITIVE = "android.content.extra.IS_SENSITIVE"

/** [sensitive] text is kept out of the preview Android shows after a copy. */
fun copyToClipboard(context: Context, text: String, sensitive: Boolean = false) {
  val clipboard = context.getSystemService(ClipboardManager::class.java) ?: return
  val clip = ClipData.newPlainText("text", copied(context, text))
  if (sensitive) clip.description.extras = PersistableBundle().apply { putBoolean(IS_SENSITIVE, true) }
  clipboard.setPrimaryClip(clip)
}

private fun copied(context: Context, text: String): String {
  if (text.length <= COPY_CHARS) return text
  Toast.makeText(context, "Too long for Android. Only the first ${"%,d".format(COPY_CHARS)} characters were copied.", Toast.LENGTH_LONG).show()
  return text.substring(0, if (text[COPY_CHARS - 1].isHighSurrogate()) COPY_CHARS - 1 else COPY_CHARS)
}

/**
 * A new file for each share, since a receiver may read its link long after the next one is made. Android
 * takes every such link back when the phone restarts, so only files from before then are deleted.
 */
private fun newSharedFile(context: Context, name: String): File {
  val shared = File(context.cacheDir, "shared")
  val sinceStart = shared.resolve(Settings.Global.getInt(context.contentResolver, Settings.Global.BOOT_COUNT, 0).toString())
  shared.listFiles()?.forEach { if (it != sinceStart) it.deleteRecursively() }
  return sinceStart.resolve(UUID.randomUUID().toString()).apply { mkdirs() }.resolve(name)
}

/** Shares [text] as a message, or as a file called [name] when it is too long for one. */
suspend fun shareText(context: Context, text: String, name: String = "reply.md") {
  val send = Intent(Intent.ACTION_SEND).setType("text/plain")
  if (text.length <= SHARE_CHARS) {
    send.putExtra(Intent.EXTRA_TEXT, text)
  } else {
    val uri =
      try {
        withContext(Dispatchers.IO) {
          val file = newSharedFile(context, safeName(name))
          file.writeText(text)
          sharedUri(context, file)
        }
      } catch (_: IOException) {
        Toast.makeText(context, "Too long to share as a message, and there was no room to make a file.", Toast.LENGTH_LONG).show()
        return
      }
    send.putExtra(Intent.EXTRA_STREAM, uri).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION).clipData = ClipData.newRawUri(null, uri)
    Toast.makeText(context, "Too long for a message, so it is shared as a file.", Toast.LENGTH_LONG).show()
  }
  context.startActivity(Intent.createChooser(send, null))
}
