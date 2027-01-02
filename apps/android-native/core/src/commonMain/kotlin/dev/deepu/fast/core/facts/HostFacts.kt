package dev.deepu.fast.core.facts

import dev.deepu.fast.core.EnvironmentId
import dev.deepu.fast.core.engine.ProviderCheckStamp
import dev.deepu.fast.core.ProjectId
import dev.deepu.fast.core.projects.WorkspaceDefaults
import dev.deepu.fast.core.projects.PermissionMode
import dev.deepu.fast.core.projects.WorkspaceMode
import dev.deepu.fast.core.lane.wire.ModelPick
import dev.deepu.fast.core.lane.wire.HostSettings
import dev.deepu.fast.core.domain.ModelOption
import dev.deepu.fast.core.domain.ModelSelection
import dev.deepu.fast.core.domain.decodeOptions
import dev.deepu.fast.core.engine.SessionIdentity
import dev.deepu.fast.core.domain.Project
import dev.deepu.fast.core.domain.RecordMap
import dev.deepu.fast.core.domain.RuntimeMode
import dev.deepu.fast.core.lane.wire.EndpointKind
import dev.deepu.fast.core.lane.wire.HostConfig
import dev.deepu.fast.core.lane.wire.UsageConfig
import dev.deepu.fast.core.lane.wire.ProjectOverrides
import dev.deepu.fast.core.lane.wire.ProviderAvailability
import dev.deepu.fast.core.lane.wire.RuntimeMode as WireRuntimeMode

/**
 * What one host offers. Pickers and settings can use the saved copy offline.
 * [live] is false until a session in this run confirms the facts.
 */
data class HostFacts(
  val environment: EnvironmentId,
  val label: String?,
  val serverVersion: String,
  val providers: List<ProviderFacts>,
  val defaults: LaunchDefaults,
  /** What each project sets for itself over [defaults], by project id. */
  val projectDefaults: Map<ProjectId, ProjectDefaults>,
  /** The broadest access an administrator lets any thread run in, or null for no limit. */
  val maxRuntime: RuntimeMode?,
  /** Where the host makes new projects. A project folder right inside it starts local until its first thread. */
  val newProjectsRoot: String?,
  val projects: List<ProjectFacts>,
  val routes: List<RouteHint>,
  val abilities: HostAbilities,
  val homeDirectory: String?,
  val scratchRoot: String?,
  val live: Boolean,
  val confirmedSession: SessionIdentity? = null,
  val projectSettingsFolded: Boolean = false,
  val favorites: List<ModelFavorite>? = null,
  val providerChecks: Map<String, ProviderCheckStamp> = emptyMap(),
  val threadGroupsEnabled: Boolean? = null,
  val deleteOldToolCalls: Boolean? = null,
  val backgroundCompactionEnabled: Boolean? = null,
  val promptSuggestionsEnabled: Boolean? = null,
  val workspaceDefaults: WorkspaceDefaults? = null,
  val guestSharingEnabled: Boolean? = null,
)

/**
 * [enabled] is the provider's on switch, which a project can flip for itself. [ready] is false for a provider that is not
 * installed or says it is unavailable; [unavailableReason] says why when the host did.
 */
data class ProviderFacts(
  val instanceId: String,
  val driver: String,
  val label: String,
  val enabled: Boolean,
  val ready: Boolean,
  val unavailableReason: String?,
  /** Empty when the host did not narrow them. */
  val runtimeModes: List<RuntimeMode>,
  val offersPlanMode: Boolean,
  val models: List<ModelFacts>,
) {
  val usable: Boolean get() = enabled && ready

  fun modelFor(name: String): ModelFacts? = models.firstOrNull { it.slug == name } ?: models.firstOrNull { name in it.aliases }
}

data class ModelFacts(val slug: String, val label: String, val shortLabel: String?, val group: String?, val isDefault: Boolean, val isLegacy: Boolean, val isCustom: Boolean, val aliases: List<String> = emptyList(), val descriptors: List<OptionDescriptor> = emptyList())

/**
 * What a new thread starts with unless the user picks otherwise. Null where the host set nothing. [fromRemote] is whether a new
 * worktree starts from the remote's newest state of its branch.
 */
data class LaunchDefaults(val instanceId: String?, val model: String?, val runtimeMode: RuntimeMode?, val worktree: Boolean?, val fromRemote: Boolean = true, val options: List<ModelOption>? = null)

/**
 * One project's own new-thread settings. A null field follows the host's. [setsModel] is true when the project names its
 * own default model, and then a null [instanceId] means the project has none. [providers] turns providers on or off here.
 */
data class ProjectDefaults(
  val setsModel: Boolean,
  val instanceId: String?,
  val model: String?,
  val runtimeMode: RuntimeMode?,
  val worktree: Boolean?,
  val fromRemote: Boolean?,
  val providers: Map<String, Boolean>,
  val options: List<ModelOption>? = null,
)

data class ProjectFacts(val id: ProjectId, val title: String, val workspaceRoot: String, val defaultModelSelection: ModelSelection? = null, val defaultThreadEnvMode: String? = null)

enum class RouteKind { Lan, Tailnet }

/** An address the host says it also answers on. A hint only: it must prove it is the same host before any credential goes there. */
data class RouteHint(val kind: RouteKind, val url: String)

data class HostAbilities(
  val forceStop: Boolean,
  val snooze: Boolean,
  val settle: Boolean,
  val attachments: Boolean,
  val renewableSessions: Boolean,
  val commandOutputStreaming: Boolean,
  val shellOlderSettled: Boolean = false,
  val sideChats: Boolean = false,
  val voiceTranscription: Boolean = false,
  val fileAttachmentMaxUploadBytes: Long? = null,
)

internal fun HostConfig.facts(environment: EnvironmentId, projects: RecordMap<Project>?, live: Boolean, session: SessionIdentity? = null, demand: UsageConfig? = null): HostFacts {
  val profiles = readProfiles(demand?.modelCapabilityProfiles)
  val capabilities = this.environment.capabilities
  return HostFacts(
    environment = environment,
    label = this.environment.label,
    serverVersion = this.environment.serverVersion,
    providers =
      providers.mapIndexed { index, provider ->
        val choices = demand?.providers?.get(index)?.models
        ProviderFacts(
          instanceId = provider.instanceId,
          driver = provider.driver,
          label = provider.displayName ?: provider.instanceId,
          enabled = provider.enabled,
          ready = provider.installed && provider.availability != ProviderAvailability.Unavailable,
          unavailableReason = provider.unavailableReason,
          runtimeModes = provider.supportedRuntimeModes.map(::runtimeMode),
          offersPlanMode = provider.showInteractionModeToggle ?: true,
          models = provider.models.mapIndexed { position, model ->
            val descriptors = choices?.get(position)?.capabilities?.let { profiles[it.optionProfileId] ?: readDescriptors(it.optionDescriptors) }
            ModelFacts(
              model.slug, model.name, model.shortName, model.subProvider, model.isDefault == true,
              model.isLegacy == true, model.isCustom, model.aliases, descriptors.orEmpty(),
            )
          },
        )
      },
    defaults =
      LaunchDefaults(
        instanceId = settings.defaultModelSelection?.let { it.instanceId ?: it.provider },
        model = settings.defaultModelSelection?.model,
        options = decodeOptions(settings.defaultModelSelection?.options),
        runtimeMode = settings.defaultRuntimeMode?.let(::runtimeMode),
        worktree = settings.defaultThreadEnvMode?.let { it == "worktree" },
        fromRemote = settings.newWorktreesStartFromOrigin != false,
      ),
    projectDefaults = projectDefaultsOf(settings.projectSettingsOverrides),
    maxRuntime = managedPolicy?.limits?.maxRuntimeMode?.let(::runtimeMode)?.takeIf { it != RuntimeMode.Unknown },
    newProjectsRoot = newProjectsRoot,
    projects = projectsOf(projects),
    routes = directEndpoints.mapNotNull { endpoint -> routeKind(endpoint.kind)?.let { RouteHint(it, endpoint.httpBaseUrl) } },
    abilities =
      HostAbilities(
        forceStop = capabilities.threadForceStop == true,
        snooze = capabilities.threadSnooze == true,
        settle = capabilities.threadSettlement == true,
        attachments = capabilities.attachmentUploads == true,
        renewableSessions = capabilities.accessTokenRenewal == true,
        commandOutputStreaming = capabilities.commandOutputStreaming == true,
        shellOlderSettled = capabilities.shellOlderSettled == true,
        sideChats = capabilities.sideChats == true,
        voiceTranscription = capabilities.voiceTranscription == true,
        fileAttachmentMaxUploadBytes = capabilities.fileAttachmentsMaxUploadBytes,
      ),
    homeDirectory = homeDirectory,
    scratchRoot = scratchWorkspaceRoot,
    live = live,
    confirmedSession = session,
    projectSettingsFolded = settings.projectSettingsFolded == true,
    threadGroupsEnabled = settings.threadGroupsEnabled,
    deleteOldToolCalls = settings.deleteOldToolCalls,
    backgroundCompactionEnabled = settings.backgroundCompactionEnabled?.takeIf {
      providers.any { it.enabled && it.driver in setOf("codex", "claudeAgent", "claude", "pi", "opencode") }
    },
    promptSuggestionsEnabled = settings.promptSuggestionsEnabled,
    workspaceDefaults = settings.workspaceDefaults(),
    favorites = settings.favorites?.let(::readFavorites),
    guestSharingEnabled = settings.guestSharingEnabled?.let { it && managedPolicy?.limits?.connect != false },
  )
}

private fun HostSettings.workspaceDefaults(): WorkspaceDefaults? {
  fun ModelPick.selection() = ModelSelection(instanceId ?: provider, model, decodeOptions(options))
  val days = when (sidebarAutoSettleAfterDays) {
    "null" -> null
    null -> 7
    else -> sidebarAutoSettleAfterDays.toIntOrNull()?.takeIf { it in 1..90 } ?: return null
  }
  return WorkspaceDefaults(
    defaultModelSelection?.selection(), fallbackModelSelection?.selection(),
    defaultThreadEnvMode?.let { mode -> WorkspaceMode.entries.find { it.wire == mode } ?: return null },
    defaultRuntimeMode?.let { mode -> PermissionMode.entries.find { it.wire == mode.wire } ?: return null } ?: PermissionMode.Full,
    sidebarAutoSettleOnMerge ?: true, days, sidebarAutoSettleKeepPullRequests ?: false,
  )
}

private fun projectDefaultsOf(overrides: Map<String, ProjectOverrides>): Map<ProjectId, ProjectDefaults> {
  if (overrides.isEmpty()) return emptyMap()
  val out = HashMap<ProjectId, ProjectDefaults>(overrides.size * 2)
  for ((id, entry) in overrides) {
    val model = entry.defaultModelSelection
    val providers = HashMap<String, Boolean>(entry.providerInstances.size * 2)
    for ((instance, override) in entry.providerInstances) override.enabled?.let { providers[instance] = it }
    out[ProjectId(id)] =
      ProjectDefaults(
        setsModel = model != null,
        instanceId = model?.value?.let { it.instanceId ?: it.provider },
        model = model?.value?.model,
        options = decodeOptions(model?.value?.options),
        runtimeMode = entry.defaultRuntimeMode?.let(::runtimeMode)?.takeIf { it != RuntimeMode.Unknown },
        worktree = entry.defaultThreadEnvMode?.let { it == "worktree" },
        fromRemote = entry.newWorktreesStartFromOrigin,
        providers = providers,
      )
  }
  return out
}

internal fun projectsOf(projects: RecordMap<Project>?): List<ProjectFacts> {
  if (projects == null || projects.isEmpty) return emptyList()
  val held = ArrayList<Project>(projects.size)
  projects.forEach { project -> if (!project.archivedAt.isPresent) held.add(project) }
  held.sortByDescending { it.updatedAt.epochMs }
  return held.map { ProjectFacts(it.id, it.title, it.workspaceRoot, it.defaultModelSelection, it.defaultThreadEnvMode) }
}

internal fun runtimeMode(mode: WireRuntimeMode): RuntimeMode =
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
