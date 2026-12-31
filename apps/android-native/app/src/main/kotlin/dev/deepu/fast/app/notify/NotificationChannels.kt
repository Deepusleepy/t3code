package dev.deepu.fast.app.notify

import android.Manifest
import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build

internal object NotificationChannels {
  const val ATTENTION = "needs_attention"
  const val FINISHED = "run_finished"

  fun create(manager: NotificationManager) {
    manager.createNotificationChannels(
      listOf(
        NotificationChannel(ATTENTION, "Needs attention", NotificationManager.IMPORTANCE_HIGH).apply {
          description = "Approvals, questions and failed runs"
        },
        NotificationChannel(FINISHED, "Run finished", NotificationManager.IMPORTANCE_DEFAULT).apply {
          description = "New results in threads you aren’t viewing"
        },
      )
    )
  }

  fun allowed(context: Context, manager: NotificationManager): Boolean =
    (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU ||
      context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED) &&
      manager.areNotificationsEnabled()
}
