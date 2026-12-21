package dev.deepu.fast.core.newthread

import dev.deepu.fast.core.EnvironmentId
import dev.deepu.fast.core.MessageId
import dev.deepu.fast.core.ProjectId
import dev.deepu.fast.core.ThreadId
import dev.deepu.fast.core.domain.Project
import dev.deepu.fast.core.domain.RuntimeMode
import dev.deepu.fast.core.domain.ShellState
import dev.deepu.fast.core.domain.ThreadSummary
import dev.deepu.fast.core.facts.HostFacts
import dev.deepu.fast.core.facts.ProviderFacts
import dev.deepu.fast.core.lane.wire.CreationSource
import dev.deepu.fast.core.lane.wire.InteractionMode as WireInteractionMode
import dev.deepu.fast.core.lane.wire.LaunchMessage
import dev.deepu.fast.core.lane.wire.LaunchThread
import dev.deepu.fast.core.lane.wire.LaunchWorkspace
import dev.deepu.fast.core.lane.wire.ModelPick as WireModelPick
import dev.deepu.fast.core.lane.wire.RuntimeMode as WireRuntimeMode
import dev.deepu.fast.core.lane.wire.WorkspaceKind
import dev.deepu.fast.core.runtime.EnvironmentModel
import dev.deepu.fast.core.runtime.LinkStatus

/** The draft as the user left it. A null choice follows the defaults. [sent] is the launch as it may have left this device. */
internal data class Draft(
  val revision: Long,
  val environment: EnvironmentId?,
  val project: ProjectPick?,
  val model: ModelPick?,
  val runtime: RuntimeMode?,
  val plan: Boolean?,
  val workspace: WorkspaceMode?,
  val text: String,
  val threadId: ThreadId,
  val commandId: String,
  val messageId: MessageId,
  val sent: LaunchThread?,
)

/** One host's projects ordered by their latest thread, and the latest thread of each, read once per shell. */
internal class ShellIndex(val projects: List<Project>, private val latestByProject: Map<ProjectId, ThreadSummary>, val latest: ThreadSummary?) {
  fun latestIn(project: ProjectId): ThreadSummary? = latestByProject[project]

  private var held: Pair<String?, List<ProjectChoice>>? = null

  /** The project choices, the same list for as long as the shell and [scratchRoot] stay the same. */
  fun choices(scratchRoot: String?): List<ProjectChoice> = held?.takeIf { it.first == scratchRoot }?.second ?: choicesOf(scratchRoot).also { held = scratchRoot to it }

  private fun choicesOf(scratchRoot: String?): List<ProjectChoice> {
    val out = ArrayList<ProjectChoice>(projects.size + 1)
    var hasScratch = false
    for (project in projects) {
      hasScratch = hasScratch || (scratchRoot != null && project.workspaceRoot.startsWith(scratchRoot))
      out += ProjectChoice(ProjectPick.Existing(project.id), project.title, project.workspaceRoot)
    }
    if (!hasScratch && scratchRoot != null) out += ProjectChoice(ProjectPick.Scratch, "Scratch", null)
    return out
  }

  companion object {
    val Empty = ShellIndex(emptyList(), emptyMap(), null)

    fun of(shell: ShellState): ShellIndex {
      val latestByProject = HashMap<ProjectId, ThreadSummary>()
      var latest: ThreadSummary? = null
      shell.threads.forEach { thread ->
        if (thread.archivedAt.isPresent || thread.deletedAt.isPresent) return@forEach
        val held = latestByProject[thread.projectId]
        if (held == null || thread.updatedAt > held.updatedAt) latestByProject[thread.projectId] = thread
        val current = latest
        if (current == null || thread.updatedAt > current.updatedAt) latest = thread
      }
      val projects = ArrayList<Project>(shell.projects.size)
      shell.projects.forEach(projects::add)
      projects.sortByDescending { project -> maxOf(latestByProject[project.id]?.updatedAt?.epochMs ?: Long.MIN_VALUE, project.updatedAt.epochMs) }
      return ShellIndex(projects, latestByProject, latest)
    }
  }
}

/** What a launch would send, resolved from the draft and the defaults. Null fields are blockers. */
internal class Resolved(
  val host: EnvironmentModel?,
  val project: ProjectPick?,
  val model: ModelPick?,
  val runtime: RuntimeMode,
  val plan: Boolean,
  val workspace: WorkspaceMode,
)

internal object NewThreadPresenter {
  private val ALL_RUNTIMES = listOf(RuntimeMode.ApprovalRequired, RuntimeMode.AutoAcceptEdits, RuntimeMode.Auto, RuntimeMode.FullAccess)
  private const val TITLE_LIMIT = 50

  fun hostOf(draft: Draft, hosts: List<EnvironmentModel>): EnvironmentModel? =
    draft.environment?.let { picked -> hosts.firstOrNull { it.id == picked } } ?: hosts.firstOrNull { it.link == LinkStatus.Online } ?: hosts.firstOrNull()

  fun present(draft: Draft, phase: LaunchPhase, hosts: List<EnvironmentModel>, facts: HostFacts?, index: ShellIndex?): NewThreadModel {
    val resolved = resolve(draft, hosts, facts, index)
    val providers = facts?.providers.orEmpty()
    val provider = providers.firstOrNull { it.instanceId == resolved.model?.instanceId }
    val sent = draft.sent
    return NewThreadModel(
      hosts = hosts,
      host = resolved.host?.id,
      projects = choices(index, facts),
      project = resolved.project,
      providers = providers,
      model = resolved.model,
      runtimes = runtimesOf(provider),
      runtime = resolved.runtime,
      canPlan = provider?.offersPlanMode == true,
      plan = resolved.plan,
      workspaces = workspacesOf(resolved.project, facts, index),
      workspace = resolved.workspace,
      text = sent?.initialMessage?.text ?: draft.text,
      locked = sent != null,
      phase = phase,
      blockers = blockers(resolved, if (sent != null) sent.initialMessage?.text.orEmpty() else draft.text),
      factsLive = facts?.live == true,
    )
  }

  fun resolve(draft: Draft, hosts: List<EnvironmentModel>, facts: HostFacts?, index: ShellIndex?): Resolved {
    val host = hostOf(draft, hosts)
    val sent = draft.sent
    if (sent != null) {
      return Resolved(
        host = host,
        project = ProjectPick.Existing(sent.projectId),
        model = ModelPick(sent.modelSelection.instanceId.orEmpty(), sent.modelSelection.model),
        runtime = runtimeOf(sent.runtimeMode),
        plan = sent.interactionMode == WireInteractionMode.Plan,
        workspace = if (sent.workspaceStrategy.type == WorkspaceKind.Worktree) WorkspaceMode.NewWorktree else WorkspaceMode.Local,
      )
    }
    val project = projectOf(draft.project, choices(index, facts))
    val recent = (project as? ProjectPick.Existing)?.let { index?.latestIn(it.id) }
    val providers = facts?.providers.orEmpty()
    val model = modelOf(draft.model, providers, recent, index?.latest, facts)
    val provider = providers.firstOrNull { it.instanceId == model?.instanceId }
    val runtimes = runtimesOf(provider)
    val runtime =
      draft.runtime?.takeIf { it in runtimes }
        ?: recent?.runtimeMode?.takeIf { it in runtimes }
        ?: facts?.defaults?.runtimeMode?.takeIf { it in runtimes }
        ?: RuntimeMode.FullAccess.takeIf { it in runtimes }
        ?: runtimes.first()
    val workspaces = workspacesOf(project, facts, index)
    val workspace =
      draft.workspace?.takeIf { it in workspaces }
        ?: WorkspaceMode.NewWorktree.takeIf { facts?.defaults?.worktree == true && it in workspaces }
        ?: WorkspaceMode.Local
    return Resolved(host, project, model, runtime, plan = provider?.offersPlanMode == true && draft.plan == true, workspace)
  }

  /** The launch a tap sends now into [projectId], or null while there is no model or no text. */
  fun launchOf(draft: Draft, resolved: Resolved, projectId: ProjectId): LaunchThread? {
    val model = resolved.model ?: return null
    val text = draft.text.trim()
    if (text.isEmpty()) return null
    return LaunchThread(
      commandId = draft.commandId,
      projectId = projectId,
      title = titleOf(text),
      modelSelection = WireModelPick(model = model.model, instanceId = model.instanceId),
      runtimeMode = wireRuntime(resolved.runtime),
      interactionMode = if (resolved.plan) WireInteractionMode.Plan else WireInteractionMode.Default,
      workspaceStrategy = LaunchWorkspace(if (resolved.workspace == WorkspaceMode.NewWorktree) WorkspaceKind.Worktree else WorkspaceKind.Root),
      creationSource = CreationSource.Mobile,
      threadId = draft.threadId,
      generateTitle = true,
      initialMessage = LaunchMessage(text = text, attachments = "[]", messageId = draft.messageId),
    )
  }

  fun titleOf(text: String): String {
    val line = text.trim().split(WHITESPACE).joinToString(" ")
    if (line.length <= TITLE_LIMIT) return line
    var end = TITLE_LIMIT
    if (line[end - 1].isHighSurrogate()) end--
    return line.substring(0, end).trimEnd() + "..."
  }

  private val WHITESPACE = Regex("\\s+")

  private fun choices(index: ShellIndex?, facts: HostFacts?): List<ProjectChoice> = (index ?: ShellIndex.Empty).choices(facts?.scratchRoot)

  private fun projectOf(picked: ProjectPick?, choices: List<ProjectChoice>): ProjectPick? =
    picked?.takeIf { pick -> choices.any { it.pick == pick } } ?: choices.firstOrNull()?.pick

  private fun modelOf(picked: ModelPick?, providers: List<ProviderFacts>, recent: ThreadSummary?, latest: ThreadSummary?, facts: HostFacts?): ModelPick? {
    fun usable(instanceId: String?, model: String?): ModelPick? {
      if (instanceId == null || model == null) return null
      val provider = providers.firstOrNull { it.instanceId == instanceId && it.usable } ?: return null
      return if (provider.models.any { it.slug == model }) ModelPick(instanceId, model) else null
    }
    return usable(picked?.instanceId, picked?.model)
      ?: usable(recent?.providerInstanceId, recent?.model)
      ?: usable(facts?.defaults?.instanceId, facts?.defaults?.model)
      ?: usable(latest?.providerInstanceId, latest?.model)
      ?: providers.firstOrNull { it.usable && it.models.isNotEmpty() }?.let { provider -> ModelPick(provider.instanceId, (provider.models.firstOrNull { it.isDefault } ?: provider.models.first()).slug) }
  }

  private fun runtimesOf(provider: ProviderFacts?): List<RuntimeMode> = provider?.runtimeModes?.filter { it != RuntimeMode.Unknown }?.ifEmpty { null } ?: ALL_RUNTIMES

  private fun workspacesOf(project: ProjectPick?, facts: HostFacts?, index: ShellIndex?): List<WorkspaceMode> {
    val existing = project as? ProjectPick.Existing ?: return listOf(WorkspaceMode.Local)
    val isRepository = index?.projects?.firstOrNull { it.id == existing.id }?.repositoryIdentity != null
    return if (isRepository && facts?.abilities?.worktreeWithoutBaseRef == true) listOf(WorkspaceMode.Local, WorkspaceMode.NewWorktree) else listOf(WorkspaceMode.Local)
  }

  private fun blockers(resolved: Resolved, text: String): Set<StartBlocker> {
    val out = HashSet<StartBlocker>(4)
    when (resolved.host?.link) {
      null -> out += StartBlocker.NoHost
      LinkStatus.Offline, LinkStatus.Failed -> out += StartBlocker.HostOffline
      LinkStatus.NeedsPairing -> out += StartBlocker.NeedsPairing
      LinkStatus.Connecting, LinkStatus.Online -> Unit
    }
    if (resolved.project == null) out += StartBlocker.NoProject
    if (resolved.model == null) out += StartBlocker.NoModel
    if (text.isBlank()) out += StartBlocker.EmptyMessage
    return out
  }

  fun runtimeOf(mode: WireRuntimeMode): RuntimeMode =
    when (mode) {
      WireRuntimeMode.ApprovalRequired -> RuntimeMode.ApprovalRequired
      WireRuntimeMode.AutoAcceptEdits -> RuntimeMode.AutoAcceptEdits
      WireRuntimeMode.Auto -> RuntimeMode.Auto
      WireRuntimeMode.FullAccess -> RuntimeMode.FullAccess
      WireRuntimeMode.Unknown -> RuntimeMode.Unknown
    }

  private fun wireRuntime(mode: RuntimeMode): WireRuntimeMode =
    when (mode) {
      RuntimeMode.ApprovalRequired -> WireRuntimeMode.ApprovalRequired
      RuntimeMode.AutoAcceptEdits -> WireRuntimeMode.AutoAcceptEdits
      RuntimeMode.Auto -> WireRuntimeMode.Auto
      RuntimeMode.FullAccess, RuntimeMode.Unknown -> WireRuntimeMode.FullAccess
    }
}
