package dev.deepu.fast.core.picker

import dev.deepu.fast.core.ProjectId
import dev.deepu.fast.core.domain.ModelOption
import dev.deepu.fast.core.domain.ModelSelection
import dev.deepu.fast.core.domain.OptionValue
import dev.deepu.fast.core.domain.Project
import dev.deepu.fast.core.domain.RuntimeLimit
import dev.deepu.fast.core.domain.RuntimeMode
import dev.deepu.fast.core.facts.*
import dev.deepu.fast.core.newthread.ModelPick

fun ModelSelection.pick() = instanceId?.let { ModelPick(it, model, options) }

fun ModelPick.selection() = ModelSelection(instanceId, model, options)

fun HostFacts.providersIn(project: ProjectId?): List<ProviderFacts> {
  val switches = projectDefaults[project]?.providers
  return providers.mapNotNull { provider ->
    provider.overridden(switches).takeIf { it.enabled }
  }
}

private fun ProviderFacts.overridden(switches: Map<String, Boolean>?) =
  switches?.get(instanceId)?.let { copy(enabled = it) } ?: this

fun HostFacts.providerIn(project: ProjectId?, pick: ModelPick?): ProviderFacts? {
  return providers.provider(pick)?.overridden(projectDefaults[project]?.providers)
}

internal fun HostFacts.defaultsIn(project: Project): ProjectDefaults? {
  val overrides = projectDefaults[project.id]
  if (projectSettingsFolded) return overrides
  val legacy = project.defaultModelSelection
  val workspace = project.defaultThreadEnvMode
  if (legacy == null && workspace == null) return overrides
  val ownModel = overrides?.setsModel == true
  return ProjectDefaults(
    setsModel = ownModel || legacy != null,
    instanceId = if (ownModel) overrides?.instanceId else legacy?.instanceId,
    model = if (ownModel) overrides?.model else legacy?.model,
    options = if (ownModel) overrides?.options else legacy?.options,
    worktree = overrides?.worktree ?: workspace?.let { it == "worktree" },
    runtimeMode = overrides?.runtimeMode,
    fromRemote = overrides?.fromRemote,
    providers = overrides?.providers.orEmpty(),
  )
}

fun ProviderFacts.visibleModels() = models.filter { !it.isLegacy || driver == "antigravity" }

fun List<ProviderFacts>.provider(pick: ModelPick?) = firstOrNull { it.instanceId == pick?.instanceId }

internal fun resolveModel(
  providers: List<ProviderFacts>,
  explicit: ModelPick?,
  project: ProjectDefaults?,
  host: LaunchDefaults?,
  remembered: ModelPick?,
): ModelPick? {
  fun eligible(pick: ModelPick?, manual: Boolean = false): ModelPick? {
    if (pick == null) return null
    val provider = providers.provider(pick)?.takeIf { it.usable } ?: return null
    val row = provider.modelFor(pick.model) ?: return null
    return pick.takeIf { manual || !row.isLegacy || provider.driver == "antigravity" }
  }
  if (explicit != null) return eligible(explicit, manual = true)
  if (project?.setsModel == true && project.instanceId != null && project.model != null) {
    eligible(ModelPick(project.instanceId, project.model, project.options))?.let { return it }
  }
  if (host?.instanceId != null && host.model != null) {
    eligible(ModelPick(host.instanceId, host.model, host.options))?.let { return it }
  }
  eligible(remembered)?.let { return it }
  var fallback: ModelPick? = null
  for (provider in providers) {
    if (!provider.usable) continue
    for (row in provider.models) {
      if (row.isLegacy && provider.driver != "antigravity") continue
      if (row.isDefault) return ModelPick(provider.instanceId, row.slug)
      if (fallback == null) fallback = ModelPick(provider.instanceId, row.slug)
    }
  }
  return fallback
}

private val modes = listOf(RuntimeMode.ApprovalRequired, RuntimeMode.AutoAcceptEdits, RuntimeMode.Auto, RuntimeMode.FullAccess)

fun runtimeChoices(provider: ProviderFacts?, ceiling: RuntimeMode?, limits: List<RuntimeLimit> = emptyList()): List<RuntimeMode> {
  val offered = provider?.runtimeModes.orEmpty()
  return modes.filter { mode ->
    (offered.isEmpty() || mode in offered) && (ceiling == null || mode <= ceiling) && limits.none { it.mode == mode }
  }
}

internal fun resolveRuntime(wanted: RuntimeMode?, provider: ProviderFacts?, ceiling: RuntimeMode?): RuntimeMode {
  val available = runtimeChoices(provider, null)
  val requested = wanted ?: RuntimeMode.FullAccess
  val compatible = if (requested in available) requested else available.firstOrNull() ?: requested
  return if (ceiling == null || compatible <= ceiling) compatible else available.lastOrNull { it <= ceiling } ?: ceiling
}

private val effortIds = setOf("reasoningEffort", "effort", "reasoning", "variant", "reasoning_effort", "thinking_level", "thought_level", "thinking")

fun ModelFacts.effort(): OptionDescriptor? =
  descriptors.firstOrNull { it.type == OptionType.Select && it.role == "reasoning" && it.options.isNotEmpty() }
    ?: descriptors.firstOrNull { it.isEffort && it.options.isNotEmpty() }

private fun ModelPick.text(id: String) = (options?.lastOrNull { it.id == id }?.value as? OptionValue.Text)?.text

fun ModelPick.effortLabel(row: ModelFacts?): String? {
  val descriptor = row?.effort() ?: return effortIds.firstNotNullOfOrNull(::text)
  val value = text(descriptor.id) ?: (descriptor.currentValue as? OptionValue.Text)?.text
  return if (value == null) descriptor.options.firstOrNull { it.isDefault }?.label
  else descriptor.options.firstOrNull { it.id == value }?.label ?: value
}

private fun ModelFacts.compatible(options: List<ModelOption>?) = options?.filter { option ->
  val descriptor = descriptors.firstOrNull { it.id == option.id } ?: return@filter false
  when (val value = option.value) {
    is OptionValue.Flag -> descriptor.type == OptionType.Boolean
    is OptionValue.Text -> descriptor.type == OptionType.Select && descriptor.options.any { it.id == value.text }
  }
}

fun ModelPick.withEffort(row: ModelFacts, id: String): ModelPick {
  val effort = row.effort() ?: return this
  if (effort.options.none { it.id == id }) return this
  val held = row.compatible(options).orEmpty().filterNot { it.id == effort.id }
  return copy(options = held + ModelOption(effort.id, OptionValue.Text(id)))
}

fun ProviderFacts.pick(row: ModelFacts, current: ModelPick?): ModelPick {
  if (current?.instanceId != instanceId) return ModelPick(instanceId, row.slug)
  if (modelFor(current.model) == row) return current
  return ModelPick(instanceId, row.slug, row.compatible(current.options)?.ifEmpty { null })
}

fun HostFacts.favoriteRows(): Set<ModelFavorite> = favorites.orEmpty().mapTo(mutableSetOf()) { item ->
  val provider = providers.firstOrNull { it.instanceId == item.provider }
  ModelFavorite(item.provider, provider?.modelFor(item.model)?.slug ?: item.model)
}
