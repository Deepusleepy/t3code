package dev.deepu.fast.app.labs

import androidx.compose.runtime.*
import dev.deepu.fast.app.admin.adminRows
import dev.deepu.fast.core.admin.AdminConnection
import dev.deepu.fast.core.admin.AdminPage
import dev.deepu.fast.core.admin.adminStore
import dev.deepu.fast.core.runtime.T3Core
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject

private val HostExperiment.field get() = when (this) {
  HostExperiment.ThreadGroups -> "threadGroupsEnabled"
  HostExperiment.DeleteOldToolCalls -> "deleteOldToolCalls"
  HostExperiment.BackgroundCompaction -> "backgroundCompactionEnabled"
}

internal fun readExperiments(config: JSONObject): Map<HostExperiment, Boolean> {
  val settings = config.getJSONObject("settings")
  val providers = config.optJSONArray("providers")
  val supportsCompaction = (0 until (providers?.length() ?: 0)).any { index ->
    val provider = providers?.optJSONObject(index) ?: return@any false
    provider.optBoolean("enabled", true) && provider.optString("driver") in
      setOf("codex", "claudeAgent", "claude", "pi", "opencode")
  }
  return buildMap {
    for (feature in HostExperiment.entries) {
      val checked = settings.opt(feature.field) as? Boolean ?: continue
      if (feature != HostExperiment.BackgroundCompaction || supportsCompaction) put(feature, checked)
    }
  }
}

private suspend fun AdminConnection.read() = withContext(Dispatchers.Default) {
  readExperiments(JSONObject(call("server.getConfig", "{}")))
}

@Composable
internal fun connectedExperiments(core: T3Core, hosts: List<LabsHost>): List<LabsHost> {
  val scope = rememberCoroutineScope()
  val rows = adminRows(remember(core) { core.adminStore(scope) }, AdminPage.Providers)
  return hosts.map { host ->
    val machine = host.machine
    val admin = rows.firstOrNull { it.host.owner == machine.owner }?.host
    val connection = admin?.connection
    if (!machine.online || host.settings.isNotEmpty() || connection == null || !admin.canRead) host
    else key(machine.owner, connection, machine.settingsWrite, admin.canWriteSettings) {
      val session = rememberCoroutineScope()
      var values by remember { mutableStateOf<Map<HostExperiment, Boolean>?>(null) }
      var busy by remember { mutableStateOf(false) }
      var failed by remember { mutableStateOf(false) }
      val writable = machine.settingsWrite && admin.canWriteSettings
      suspend fun refresh(feature: HostExperiment? = null, enabled: Boolean = false) {
        if (busy) return
        busy = true
        failed = false
        try {
          if (feature != null) {
            check(writable && connection.read()[feature] == !enabled)
            val payload = JSONObject().put("patch", JSONObject().put(feature.field, enabled))
            connection.call("server.updateSettings", payload.toString())
          }
          values = connection.read()
          if (feature != null) check(values?.get(feature) == enabled)
        } catch (cancelled: CancellationException) {
          throw cancelled
        } catch (_: Exception) {
          failed = true
        } finally {
          busy = false
        }
      }
      LaunchedEffect(Unit) { refresh() }
      val notice = when {
        failed -> "Settings couldn’t be confirmed. Tap to reload."
        values == null -> "Loading settings…"
        values.isNullOrEmpty() -> "No supported experimental features."
        !writable -> "Read-only access"
        else -> null
      }
      host.copy(
        settings = values.orEmpty().mapValues { (feature, checked) ->
          HostSetting(checked, if (!writable || busy || failed) null else { enabled ->
            session.launch { refresh(feature, enabled) }
          })
        },
        notice = notice,
        retry = if (failed) { { session.launch { refresh() } } } else null,
      )
    }
  }
}
