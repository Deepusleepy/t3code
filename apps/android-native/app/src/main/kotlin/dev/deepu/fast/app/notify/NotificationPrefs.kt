package dev.deepu.fast.app.notify

import android.content.Context
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow

internal enum class NotificationMode(val key: String) {
  Off("off"),
  NeedsAttentionOnly("needs_attention_only"),
  All("all"),
}

internal class NotificationPrefs(context: Context) {
  private val storage = context.applicationContext.getSharedPreferences("notifications", Context.MODE_PRIVATE)
  private val current = MutableStateFlow(storage.all["mode"].let { saved ->
    NotificationMode.entries.firstOrNull { it.key == saved } ?: NotificationMode.Off
  })
  val mode = current.asStateFlow()

  fun setMode(mode: NotificationMode) {
    storage.edit().putString("mode", mode.key).apply()
    current.value = mode
  }
}
