package dev.deepu.fast.app.home

import android.content.Context
import android.content.SharedPreferences
import android.util.JsonReader
import android.util.JsonToken
import androidx.compose.runtime.*
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.platform.LocalContext
import dev.deepu.fast.core.EnvironmentId
import dev.deepu.fast.core.present.HomeOptions
import dev.deepu.fast.core.runtime.EnvironmentModel
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.withContext
import org.json.JSONArray

internal suspend fun <T> observePreferences(
  context: Context,
  name: String,
  invalidate: (String?) -> Unit,
  read: (Map<String, *>) -> T,
  publish: (SharedPreferences, T) -> Unit,
) {
  val changes = Channel<Unit>(Channel.CONFLATED)
  val listener = SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
    invalidate(key)
    changes.trySend(Unit)
  }
  val (store, initial) = withContext(Dispatchers.IO) {
    val prefs = context.getSharedPreferences(name, Context.MODE_PRIVATE)
    prefs.registerOnSharedPreferenceChangeListener(listener)
    prefs to read(prefs.all)
  }
  try {
    var snapshot = initial
    while (true) {
      if (!changes.tryReceive().isSuccess) {
        publish(store, snapshot)
        changes.receive()
      }
      snapshot = withContext(Dispatchers.IO) { read(store.all) }
    }
  } finally {
    store.unregisterOnSharedPreferenceChangeListener(listener)
  }
}

private fun Map<String, *>.keysFor(name: String): Set<String>? {
  val raw = this[name] ?: return emptySet()
  return runCatching {
    JsonReader((raw as String).reader()).use { reader ->
      reader.beginArray()
      val keys = buildSet {
        while (reader.hasNext()) {
          require(reader.peek() == JsonToken.STRING)
          add(reader.nextString().also { require(it.isNotBlank()) })
        }
      }
      reader.endArray()
      require(reader.peek() == JsonToken.END_DOCUMENT)
      keys
    }
  }.getOrNull()
}

private data class HomeSettings(
  val options: HomeOptions,
  val valid: Boolean,
  val rows: RowPreferences,
)

internal data class RowPreferences(
  val working: Boolean = true,
  val computer: Boolean = true,
  val provider: Boolean = true,
  val order: List<String> = emptyList(),
)

internal class HomePrefs {
  var rows by mutableStateOf(RowPreferences())
    private set

  fun update(next: RowPreferences) {
    rows = next
    store?.edit()?.putBoolean("working", next.working)?.putBoolean("computer", next.computer)
      ?.putBoolean("provider", next.provider)?.putString("rowOrder", JSONArray(next.order).toString())?.apply()
  }

  private var store by mutableStateOf<SharedPreferences?>(null)
  val loaded get() = store != null
  var visibilityKnown by mutableStateOf(false)
    private set
  var visibilityVersion by mutableIntStateOf(0)
    private set
  var options by mutableStateOf(HomeOptions())
    private set

  suspend fun observe(context: Context) = observePreferences(context, "home", { key ->
    if (key == null || key == "hidden") {
      visibilityKnown = false
      visibilityVersion++
    }
  }, { data ->
    val hidden = data.keysFor("hidden")
    val options = HomeOptions(
      disabledEnvironmentIds = hidden.orEmpty(),
      foldersMode = data["folders"] as? Boolean ?: false,
      collapsedFolderKeys = data.keysFor("collapsed").orEmpty(),
      showAllFolderKeys = data.keysFor("expanded").orEmpty(),
      toggledGroupKeys = data.keysFor("groups").orEmpty(),
    )
    HomeSettings(options, hidden != null, RowPreferences(
      data["working"] != false, data["computer"] != false, data["provider"] != false,
      data.keysFor("rowOrder").orEmpty().toList(),
    ))
  }) { prefs, (next, valid, rowOptions) ->
    Snapshot.withMutableSnapshot {
      rows = rowOptions
      store = prefs
      options = next
      visibilityKnown = valid
    }
  }

  fun displayOptions(hosts: List<EnvironmentModel>) =
    if (visibilityKnown) options else options.copy(disabledEnvironmentIds = disabled(hosts))

  fun disabled(hosts: List<EnvironmentModel>) =
    when {
      !loaded -> emptySet()
      visibilityKnown -> options.disabledEnvironmentIds
      else -> hosts.mapTo(mutableSetOf()) { it.id.value }
    }

  fun allows(id: EnvironmentId?) = visibilityKnown && id != null && id.value !in options.disabledEnvironmentIds

  private fun save(name: String, keys: Set<String>) {
    store?.edit()?.putString(name, JSONArray(keys.toList()).toString())?.apply()
  }

  fun enable(id: EnvironmentId, enabled: Boolean, hosts: List<EnvironmentModel>) {
    val hidden = disabled(hosts)
    save("hidden", if (enabled) hidden - id.value else hidden + id.value)
  }

  fun folders(enabled: Boolean) {
    options = options.copy(foldersMode = enabled)
    store?.edit()?.putBoolean("folders", enabled)?.apply()
  }

  fun collapsed(keys: Set<String>) {
    options = options.copy(collapsedFolderKeys = keys)
    save("collapsed", keys)
  }

  fun expanded(keys: Set<String>) {
    options = options.copy(showAllFolderKeys = keys)
    save("expanded", keys)
  }

  fun groups(keys: Set<String>) {
    options = options.copy(toggledGroupKeys = keys)
    save("groups", keys)
  }
}

@Composable
internal fun rememberHomePrefs(): HomePrefs {
  val context = LocalContext.current.applicationContext
  val prefs = remember(context) { HomePrefs() }
  LaunchedEffect(prefs) { prefs.observe(context) }
  return prefs
}
