package dev.deepu.fast.core.engine

import dev.deepu.fast.core.evidence.JsonTree
import dev.deepu.fast.core.evidence.JsonTree.Arr
import dev.deepu.fast.core.evidence.JsonTree.Obj
import dev.deepu.fast.core.evidence.JsonTree.Str
import dev.deepu.fast.core.evidence.pretty
import dev.deepu.fast.core.lane.wire.DirectEndpoint
import dev.deepu.fast.core.lane.wire.HostConfig
import dev.deepu.fast.core.lane.wire.HostProvider
import dev.deepu.fast.core.lane.wire.HostSettings
import dev.deepu.fast.core.wire.JsonReader
import dev.deepu.fast.core.wire.WireFault

data class ProviderCheckStamp(val checkedAt: String, val usageLimitsCheckedAt: String?, val versionAdvisoryCheckedAt: String?)

internal class ConfigDelta(val type: String, payload: String) {
  private val fields = JsonTree.parse(payload) as? Obj ?: throw WireFault("invalid config delta")

  fun checks(): Map<String, ProviderCheckStamp> = stamps(fields["providers"] as? Arr)

  fun apply(base: HostConfig): HostConfig =
    when (type) {
      "providerStatuses", "providerStatusDeltas" -> {
        val providers = fields["providers"] as? Arr ?: throw WireFault("missing providers")
        base.copy(providers = providers.items.mapNotNull { item ->
          val provider = item as? Obj ?: return@mapNotNull null
          if (type == "providerStatusDeltas" && provider["models"] == null) {
            val id = provider.string("instanceId")
            val held = base.providers.firstOrNull { it.instanceId == id } ?: throw WireFault("missing provider base")
            HostProvider.read(Obj(provider.members + ("models" to Arr(emptyList()))).reader()).copy(models = held.models)
          } else HostProvider.read(provider.reader())
        })
      }
      "settingsUpdated" -> base.copy(settings = HostSettings.read(fields["settings"].reader()))
      "settingsPatched" -> {
        val prior = JsonTree.parse(buildString { base.settings.write(this) }) as Obj
        val set = fields["set"] as? Obj ?: throw WireFault("missing settings patch")
        val reset = (fields["reset"] as? Arr)?.items.orEmpty().mapNotNull { (it as? Str)?.value }
        val merged = prior.members.filter { it.first !in reset && set[it.first] == null } + set.members
        base.copy(settings = HostSettings.read(Obj(merged).reader()))
      }
      "discoveryUpdated" -> {
        val endpoints = fields["directEndpoints"] as? Arr
        if (endpoints == null) base else base.copy(directEndpoints = endpoints.items.map { DirectEndpoint.read(it.reader()) })
      }
      else -> base
    }

  private fun JsonTree?.reader() = JsonReader(this?.pretty(Int.MAX_VALUE) ?: throw WireFault("invalid config field"))

  companion object {
    fun stamps(text: String): Map<String, ProviderCheckStamp> = stamps(JsonTree.parse(text) as? Arr)

    private fun stamps(array: Arr?): Map<String, ProviderCheckStamp> = buildMap {
      for (item in array?.items.orEmpty()) {
        val stamp = item as? Obj ?: continue
        val id = stamp.string("instanceId") ?: continue
        put(id, ProviderCheckStamp(stamp.string("checkedAt") ?: continue, stamp.string("usageLimitsCheckedAt"), stamp.string("versionAdvisoryCheckedAt")))
      }
    }
  }
}
