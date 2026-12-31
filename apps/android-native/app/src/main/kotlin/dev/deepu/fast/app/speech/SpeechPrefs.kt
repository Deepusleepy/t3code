package dev.deepu.fast.app.speech

import android.content.Context
import dev.deepu.fast.core.EnvironmentId
import dev.deepu.fast.core.speech.SpeechSettings
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

internal class SpeechPrefs(context: Context, private val scope: CoroutineScope) {
  private val app = context.applicationContext
  private val current = MutableStateFlow<SpeechSettings?>(null)
  val state = current.asStateFlow()
  private val writes = Mutex()

  init {
    scope.launch {
      current.value = withContext(Dispatchers.IO) {
        val saved = app.getSharedPreferences("speech", Context.MODE_PRIVATE).all
        val host = saved["host"]
        when {
          host == null -> SpeechSettings(saved["enabled"] == true)
          host is String && host.isNotBlank() -> SpeechSettings(saved["enabled"] == true, EnvironmentId(host))
          else -> SpeechSettings()
        }
      }
    }
  }

  fun set(value: SpeechSettings) {
    if (current.value == null) return
    current.value = value
    scope.launch {
      writes.withLock {
        if (value != current.value) return@withLock
        withContext(Dispatchers.IO) {
          app.getSharedPreferences("speech", Context.MODE_PRIVATE).edit()
            .putBoolean("enabled", value.enabled)
            .putString("host", value.hostId?.value)
            .apply()
        }
      }
    }
  }
}
