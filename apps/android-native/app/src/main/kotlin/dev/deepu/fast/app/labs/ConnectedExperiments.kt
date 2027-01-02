package dev.deepu.fast.app.labs

import androidx.compose.runtime.*
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.deepu.fast.core.admin.AdminConnection
import dev.deepu.fast.core.admin.adminHosts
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
  val facts by core.facts.collectAsStateWithLifecycle()
  val rows by remember(core) { core.adminHosts() }.collectAsStateWithLifecycle(emptyList())
  return hosts.map { host ->
    val machine = host.machine
    val admin = rows.firstOrNull { it.owner == machine.owner }
    val connection = admin?.connection
    val config = facts[machine.owner.env]
    val cached = remember(config) {
      buildMap {
        config?.threadGroupsEnabled?.let { put(HostExperiment.ThreadGroups, it) }
        config?.deleteOldToolCalls?.let { put(HostExperiment.DeleteOldToolCalls, it) }
        config?.backgroundCompactionEnabled?.let { put(HostExperiment.BackgroundCompaction, it) }
      }
    }
    if (!machine.online || host.settings.isNotEmpty() || admin?.canRead == false) host
    else if (connection == null) host.copy(settings = cached.mapValues { HostSetting(it.value, null) })
    else key(machine.owner, connection, machine.settingsWrite, admin.canWriteSettings, cached) {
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
            val currentValues = if (config?.live == true && cached.containsKey(feature)) cached else connection.read()
            check(writable && currentValues[feature] == !enabled)
            val payload = JSONObject().put("patch", JSONObject().put(feature.field, enabled))
            val updatedRaw = connection.call("server.updateSettings", payload.toString())
            val fromReply = runCatching {
              val obj = JSONObject(updatedRaw)
              if (obj.has("settings")) readExperiments(obj) else null
            }.getOrNull()
            values = fromReply ?: if (config?.live == true) currentValues + (feature to enabled) else connection.read()
            check(values?.get(feature) == enabled)
          } else {
            values = if (config?.live == true && cached.isNotEmpty()) cached else connection.read()
          }
        } catch (cancelled: CancellationException) {
          throw cancelled
        } catch (_: Exception) {
          failed = true
        } finally {
          busy = false
        }
      }
      LaunchedEffect(config?.live, cached) {
        if (config?.live == true && cached.isNotEmpty()) values = cached else if (values == null) refresh()
      }
      val notice = when {
        failed -> "Settings couldn’t be confirmed. Tap to reload."
        values == null -> null
        values.isNullOrEmpty() -> "No supported experimental features."
        !writable -> "Read-only access"
        else -> null
      }
      host.copy(
        settings = (values ?: cached).mapValues { (feature, checked) ->
          HostSetting(checked, if (!writable || values == null || busy || failed) null else { enabled ->
            session.launch { refresh(feature, enabled) }
          })
        },
        notice = notice,
        retry = if (failed) { { session.launch { refresh() } } } else null,
      )
    }
  }
}
