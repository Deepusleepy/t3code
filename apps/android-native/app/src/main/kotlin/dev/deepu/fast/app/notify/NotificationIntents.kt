package dev.deepu.fast.app.notify

import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.net.Uri
import dev.deepu.fast.app.LaunchRequest
import dev.deepu.fast.app.MainActivity
import dev.deepu.fast.core.ThreadRef

internal object NotificationIntents {
  fun uri(ref: ThreadRef): Uri =
    Uri.Builder()
      .scheme(LaunchRequest.SCHEME)
      .authority("threads")
      .appendPath(ref.environmentId.value)
      .appendPath(ref.threadId.value)
      .build()

  fun open(context: Context, ref: ThreadRef): PendingIntent {
    val intent = Intent(Intent.ACTION_VIEW, uri(ref), context, MainActivity::class.java)
      .addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
    return PendingIntent.getActivity(context, 0, intent, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
  }
}
