package dev.deepu.fast.app.prefs

import android.content.Context
import android.content.SharedPreferences
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

internal class AsyncPrefsStore<T : Any>(
  context: Context,
  scope: CoroutineScope,
  firstFrame: Deferred<Unit>,
  name: String,
  default: T,
  read: (Map<String, *>) -> T?,
  write: SharedPreferences.Editor.(T) -> Unit,
) {
  private val current = MutableStateFlow(default)
  val state = current.asStateFlow()
  private val changes = Channel<(T) -> T>(Channel.UNLIMITED)

  init {
    val app = context.applicationContext
    scope.launch(Dispatchers.IO) {
      firstFrame.await()
      val prefs = app.getSharedPreferences(name, Context.MODE_PRIVATE)
      current.value = runCatching { read(prefs.all) }.getOrNull() ?: default
      for (change in changes) {
        val next = change(current.value)
        if (prefs.edit().apply { write(next) }.commit()) current.value = next
      }
    }.invokeOnCompletion { changes.cancel() }
  }

  fun update(change: (T) -> T) = changes.trySend(change).isSuccess
}
