package dev.deepu.fast.app.ui

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.widget.Toast

/** Android drops the app when one hand-off to another process nears a megabyte, two bytes a character. */
private const val HANDOFF_CHARS = 400_000

fun copyToClipboard(context: Context, text: String) {
  val clipboard = context.getSystemService(ClipboardManager::class.java) ?: return
  clipboard.setPrimaryClip(ClipData.newPlainText("text", handoff(context, text, "copied")))
}

fun shareText(context: Context, text: String) {
  val send = Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_TEXT, handoff(context, text, "shared"))
  context.startActivity(Intent.createChooser(send, null))
}

private fun handoff(context: Context, text: String, done: String): String {
  if (text.length <= HANDOFF_CHARS) return text
  Toast.makeText(context, "Too long for Android. Only the first ${"%,d".format(HANDOFF_CHARS)} characters were $done.", Toast.LENGTH_LONG).show()
  return text.substring(0, if (text[HANDOFF_CHARS - 1].isHighSurrogate()) HANDOFF_CHARS - 1 else HANDOFF_CHARS)
}
