package dev.deepu.fast.core.facts

import dev.deepu.fast.core.EnvironmentId
import dev.deepu.fast.core.ProjectId
import dev.deepu.fast.core.domain.Project
import dev.deepu.fast.core.domain.RecordMap
import dev.deepu.fast.core.domain.RuntimeMode
import dev.deepu.fast.core.lane.wire.EndpointKind
import dev.deepu.fast.core.lane.wire.HostConfig
import dev.deepu.fast.core.lane.wire.ProviderAvailability
import dev.deepu.fast.core.lane.wire.RuntimeMode as WireRuntimeMode

/**
 * What one host offers, kept on this device so a picker or a settings screen draws its first frame
 * before any socket opens. [live] is false until this run's session confirmed them; until then they
 * are what the host said the last time it was reached.
 */
data class HostFacts(
  val environment: EnvironmentId,
  val label: String?,
  val serverVersion: String,
  val providers: List<ProviderFacts>,
  val defaults: LaunchDefaults,
  val projects: List<ProjectFacts>,
  val routes: List<RouteHint>,
  val abilities: HostAbilities,
  val homeDirectory: String?,
  val scratchRoot: String?,
  val live: Boolean,
)

/** [usable] is false for a provider that is off, not installed or says it is unavailable; [unavailableReason] says why when the host did. */
data class ProviderFacts(
  val instanceId: String,
  val driver: String,
  val label: String,
  val usable: Boolean,
  val unavailableReason: String?,
  /** Empty when the host did not narrow them. */
  val runtimeModes: List<RuntimeMode>,
  val offersPlanMode: Boolean,
  val models: List<ModelFacts>,
)

data class ModelFacts(val slug: String, val label: String, val shortLabel: String?, val group: String?, val isDefault: Boolean, val isLegacy: Boolean, val isCustom: Boolean)

/** What a new thread starts with unless the user picks otherwise. Null where the host set nothing. */
data class LaunchDefaults(val instanceId: String?, val model: String?, val runtimeMode: RuntimeMode?, val worktree: Boolean?)

data class ProjectFacts(val id: ProjectId, val title: String, val workspaceRoot: String)

enum class RouteKind { Lan, Tailnet }

/** An address the host says it also answers on. A hint only: it must prove it is the same host before any credential goes there. */
data class RouteHint(val kind: RouteKind, val url: String)

data class HostAbilities(
  val forceStop: Boolean,
  val snooze: Boolean,
  val settle: Boolean,
  val worktreeWithoutBaseRef: Boolean,
  val attachments: Boolean,
  val renewableSessions: Boolean,
)

internal fun HostConfig.facts(environment: EnvironmentId, projects: RecordMap<Project>?, live: Boolean): HostFacts {
  val capabilities = this.environment.capabilities
  return HostFacts(
    environment = environment,
    label = this.environment.label,
    serverVersion = this.environment.serverVersion,
    providers =
      providers.map { provider ->
        ProviderFacts(
          instanceId = provider.instanceId,
          driver = provider.driver,
          label = provider.displayName ?: provider.instanceId,
          usable = provider.enabled && provider.installed && provider.availability != ProviderAvailability.Unavailable,
          unavailableReason = provider.unavailableReason,
          runtimeModes = provider.supportedRuntimeModes.map(::runtimeMode),
          offersPlanMode = provider.showInteractionModeToggle ?: true,
          models = provider.models.map { ModelFacts(it.slug, it.name, it.shortName, it.subProvider, it.isDefault == true, it.isLegacy == true, it.isCustom) },
        )
      },
    defaults =
      LaunchDefaults(
        instanceId = settings.defaultModelSelection?.instanceId,
        model = settings.defaultModelSelection?.model,
        runtimeMode = settings.defaultRuntimeMode?.let(::runtimeMode),
        worktree = settings.defaultThreadEnvMode?.let { it == "worktree" },
      ),
    projects = projectsOf(projects),
    routes = directEndpoints.mapNotNull { endpoint -> routeKind(endpoint.kind)?.let { RouteHint(it, endpoint.httpBaseUrl) } },
    abilities =
      HostAbilities(
        forceStop = capabilities.threadForceStop == true,
        snooze = capabilities.threadSnooze == true,
        settle = capabilities.threadSettlement == true,
        worktreeWithoutBaseRef = capabilities.worktreeLaunchWithoutBaseRef == true,
        attachments = capabilities.attachmentUploads == true,
        renewableSessions = capabilities.accessTokenRenewal == true,
      ),
    homeDirectory = homeDirectory,
    scratchRoot = scratchWorkspaceRoot,
    live = live,
  )
}

internal fun projectsOf(projects: RecordMap<Project>?): List<ProjectFacts> {
  if (projects == null || projects.isEmpty) return emptyList()
  val held = ArrayList<Project>(projects.size)
  projects.forEach(held::add)
  held.sortByDescending { it.updatedAt.epochMs }
  return held.map { ProjectFacts(it.id, it.title, it.workspaceRoot) }
}

private fun runtimeMode(mode: WireRuntimeMode): RuntimeMode =
  when (mode) {
    WireRuntimeMode.ApprovalRequired -> RuntimeMode.ApprovalRequired
    WireRuntimeMode.AutoAcceptEdits -> RuntimeMode.AutoAcceptEdits
    WireRuntimeMode.Auto -> RuntimeMode.Auto
    WireRuntimeMode.FullAccess -> RuntimeMode.FullAccess
    WireRuntimeMode.Unknown -> RuntimeMode.Unknown
  }

private fun routeKind(kind: EndpointKind): RouteKind? =
  when (kind) {
    EndpointKind.Lan -> RouteKind.Lan
    EndpointKind.Tailnet -> RouteKind.Tailnet
    EndpointKind.Unknown -> null
  }
