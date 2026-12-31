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
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject

internal class TabLayoutPrefs {
  var layout by mutableStateOf(TabLayout.Default)
    private set
  private var store: SharedPreferences? = null
  private val pending = mutableListOf<(TabLayout) -> TabLayout>()

  suspend fun load(context: Context) {
    if (store != null) return
    val (storage, saved) = withContext(Dispatchers.IO) {
      val prefs = context.getSharedPreferences("tabs", Context.MODE_PRIVATE)
      prefs to decode(prefs.all["layout"] as? String)
    }
    if (store != null) return
    store = storage
    layout = pending.fold(saved) { current, edit -> edit(current) }
    if (pending.isNotEmpty()) {
      pending.clear()
      save(storage)
    }
  }

  fun move(tab: TabDestination, up: Boolean) = update { it.move(tab, up) }
  fun setVisible(tab: TabDestination, show: Boolean) = update { it.setVisible(tab, show) }
  fun reset() = update { TabLayout.Default }

  private fun update(edit: (TabLayout) -> TabLayout) {
    layout = edit(layout)
    val storage = store
    if (storage == null) pending.add(edit) else save(storage)
  }

  private fun save(storage: SharedPreferences) {
    val json = JSONObject()
      .put("order", JSONArray(layout.order.map { it.id }))
      .put("hidden", JSONArray(layout.hidden.map { it.id }))
    storage.edit().putString("layout", json.toString()).apply()
  }

  private fun decode(raw: String?): TabLayout {
    if (raw == null) return TabLayout.Default
    return try {
      val json = JSONObject(raw)
      TabLayout.restore(json.getJSONArray("order").ids(), json.getJSONArray("hidden").ids())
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
  LaunchedEffect(prefs) { prefs.load(context) }
  return prefs
}
