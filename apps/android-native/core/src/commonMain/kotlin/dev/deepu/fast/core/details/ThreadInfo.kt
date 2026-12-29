package dev.deepu.fast.core.details

import dev.deepu.fast.core.RunId
import dev.deepu.fast.core.domain.*
import dev.deepu.fast.core.facts.ProviderFacts

fun ThreadDetails.runningStep(active: RunId?): String? {
  if (active == null) return null
  return plans.asReversed().firstNotNullOfOrNull { plan ->
    if ((plan.reportedByRunId ?: plan.runId) == active) plan.steps.firstOrNull { it.status == "running" }?.text else null
  }
}

fun UsageLimits.forModel(provider: ProviderFacts, model: String?): UsageLimits {
  val offered = model?.let(provider::modelFor)
  val names = listOfNotNull(model, offered?.slug)
  return copy(windows = windows.filter { window ->
    (window.modelIds.isEmpty() || names.any { it in window.modelIds }) &&
      (window.providerIds.isEmpty() || provider.instanceId in window.providerIds || offered?.group in window.providerIds ||
        names.any { it.substringBefore('/') in window.providerIds })
  })
}

val HostResources.volumes: List<HostDisk>
  get() {
    if (disks.isNotEmpty()) return disks.distinctBy { it.mount }
    val total = diskTotalBytes ?: return emptyList()
    val free = diskFreeBytes ?: return emptyList()
    return listOf(HostDisk("", free, total, false, false))
  }
