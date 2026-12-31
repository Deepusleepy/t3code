package dev.deepu.fast.app.home

import android.content.Context
import android.content.SharedPreferences
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import dev.deepu.fast.core.EnvironmentId
import dev.deepu.fast.core.present.HomeOptions
import org.json.JSONArray

internal class HomePrefs(context: Context) : SharedPreferences.OnSharedPreferenceChangeListener {
  private val store = context.getSharedPreferences("home", Context.MODE_PRIVATE)

  private fun keys(name: String): Set<String> {
    val values = JSONArray(store.getString(name, "[]"))
    return buildSet { for (i in 0 until values.length()) add(values.getString(i)) }
  }

  private fun read() = HomeOptions(
    disabledEnvironmentIds = keys("hidden"),
    foldersMode = store.getBoolean("folders", false),
    collapsedFolderKeys = keys("collapsed"),
    showAllFolderKeys = keys("expanded"),
    toggledGroupKeys = keys("groups"),
  )

  var options by mutableStateOf(read())
    private set

  fun observe() {
    store.registerOnSharedPreferenceChangeListener(this)
    options = read()
  }

  fun stop() = store.unregisterOnSharedPreferenceChangeListener(this)

  override fun onSharedPreferenceChanged(sharedPreferences: SharedPreferences, key: String?) {
    options = read()
  }

  private fun save(name: String, keys: Set<String>) {
    store.edit().putString(name, JSONArray(keys.toList()).toString()).apply()
  }

  fun enable(id: EnvironmentId, enabled: Boolean) {
    val hidden = options.disabledEnvironmentIds
    save("hidden", if (enabled) hidden - id.value else hidden + id.value)
  }

  fun folders(enabled: Boolean) = store.edit().putBoolean("folders", enabled).apply()
  fun collapsed(keys: Set<String>) = save("collapsed", keys)
  fun expanded(keys: Set<String>) = save("expanded", keys)
  fun groups(keys: Set<String>) = save("groups", keys)
}

@Composable
internal fun rememberHomePrefs(): HomePrefs {
  val context = LocalContext.current.applicationContext
  val prefs = remember(context) { HomePrefs(context) }
  DisposableEffect(prefs) {
    prefs.observe()
    onDispose { prefs.stop() }
  }
  return prefs
}
