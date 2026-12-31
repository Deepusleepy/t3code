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
  private val initial = storage.all
  var requested = initial["requested"] == true
    private set
  private val current = MutableStateFlow(initial["mode"].let { saved ->
    NotificationMode.entries.firstOrNull { it.key == saved } ?: NotificationMode.Off
  })
  val mode = current.asStateFlow()

  fun markRequested() {
    requested = true
    storage.edit().putBoolean("requested", true).apply()
  }

  fun setMode(mode: NotificationMode) {
    storage.edit().putString("mode", mode.key).apply()
    current.value = mode
  }
}
