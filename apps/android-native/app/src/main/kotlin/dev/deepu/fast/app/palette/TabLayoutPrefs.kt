package dev.deepu.fast.app.palette

import android.content.Context
import android.content.SharedPreferences
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import dev.deepu.fast.app.FastApp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject

internal class TabLayoutPrefs {
  var layout by mutableStateOf(TabLayout.Default)
    private set
  private var store by mutableStateOf<SharedPreferences?>(null)
  val loaded get() = store != null
  private val pending = mutableListOf<(TabLayout) -> TabLayout>()

  suspend fun load(context: Context) {
    if (loaded) return
    val (storage, saved) = withContext(Dispatchers.IO) {
      val prefs = context.getSharedPreferences("tabs", Context.MODE_PRIVATE)
      prefs to decode(prefs.all["layout"] as? String)
    }
    if (loaded) return
    layout = pending.fold(saved) { current, edit -> edit(current) }
    pending.clear()
    store = storage
    if (layout != saved) save(storage)
  }

  fun move(tab: TabDestination, up: Boolean, inboxEnabled: Boolean = true) = update { it.move(tab, up, inboxEnabled) }
  fun setVisible(tab: TabDestination, show: Boolean, inboxEnabled: Boolean = true) = update { it.setVisible(tab, show, inboxEnabled) }
  fun arrange(order: List<TabDestination>, shown: List<TabDestination>) = update { it.arrange(order, shown) }
  fun reset() = update { TabLayout.Default }

  private fun update(edit: (TabLayout) -> TabLayout) {
    val storage = store
    if (storage == null) pending.add(edit)
    val next = edit(layout)
    if (next == layout) return
    layout = next
    if (storage != null) save(storage)
  }

  private fun save(storage: SharedPreferences) {
    val json = JSONObject()
      .put("hideChats", TabDestination.Chats in layout.hidden)
      .put("order", JSONArray(layout.order.map { it.id }))
      .put("hidden", JSONArray(layout.hidden.map { it.id }))
    storage.edit().putString("layout", json.toString()).apply()
  }

  private fun decode(raw: String?): TabLayout {
    if (raw == null) return TabLayout.Default
    return try {
      val json = JSONObject(raw)
      val order = json.getJSONArray("order").ids()
      val hidden = json.getJSONArray("hidden").ids()
      val layout = TabLayout.restore(order, hidden)
      if (!json.optBoolean("hideChats") || TabDestination.Chats.id !in hidden) layout else {
        val editable = layout.order.filter { it != TabDestination.Inbox && it != TabDestination.Settings && it != TabDestination.Schedules }
        layout.arrange(editable, editable.filterNot { it.id in hidden }.take(3))
      }
    } catch (_: JSONException) {
      TabLayout.Default
    }
  }

  private fun JSONArray.ids() = (0 until length()).mapNotNull { opt(it) as? String }
}

@Composable
internal fun rememberTabLayoutPrefs(): TabLayoutPrefs {
  val context = LocalContext.current.applicationContext
  val prefs = remember(context) { TabLayoutPrefs() }
  LaunchedEffect(prefs) {
    (context as? FastApp)?.firstFrame?.await()
    prefs.load(context)
  }
  return prefs
}
