package dev.deepu.fast.core.newthread

import dev.deepu.fast.core.EnvironmentId
import dev.deepu.fast.core.MessageId
import dev.deepu.fast.core.ProjectId
import dev.deepu.fast.core.ThreadId
import dev.deepu.fast.core.attach.HeldImages
import dev.deepu.fast.core.attach.ImageRules
import dev.deepu.fast.core.attach.StoredRead
import dev.deepu.fast.core.domain.Project
import dev.deepu.fast.core.domain.RuntimeMode
import dev.deepu.fast.core.domain.ShellState
import dev.deepu.fast.core.domain.ThreadSummary
import dev.deepu.fast.core.facts.HostFacts
import dev.deepu.fast.core.facts.LaunchDefaults
import dev.deepu.fast.core.facts.ProjectDefaults
import dev.deepu.fast.core.facts.ProviderFacts
import dev.deepu.fast.core.lane.wire.CreationSource
import dev.deepu.fast.core.lane.wire.InteractionMode as WireInteractionMode
import dev.deepu.fast.core.lane.wire.LaunchMessage
import dev.deepu.fast.core.lane.wire.LaunchThread
import dev.deepu.fast.core.lane.wire.LaunchWorkspace
import dev.deepu.fast.core.lane.wire.ModelPick as WireModelPick
import dev.deepu.fast.core.lane.wire.RuntimeMode as WireRuntimeMode
import dev.deepu.fast.core.lane.wire.WorkspaceKind
import dev.deepu.fast.core.outbox.AttachmentRef
import dev.deepu.fast.core.outbox.CommandWire
import dev.deepu.fast.core.runtime.EnvironmentModel
import dev.deepu.fast.core.runtime.LinkStatus
import kotlin.concurrent.Volatile

/**
 * The draft as the user left it. A null choice follows the defaults. [lastModel] is the model the user last picked on this
 * device, the default when neither the project nor its host names one. [sent] is the launch as it may have left this device.
 */
internal data class Draft(
  val environment: EnvironmentId?,
  val project: ProjectPick?,
  val model: ModelPick?,
  val lastModel: ModelPick?,
  val runtime: RuntimeMode?,
  val plan: Boolean?,
  val workspace: WorkspaceMode?,
  /** The branch a new worktree starts from, when the user picked one. */
  val base: String?,
  val text: String,
  val threadId: ThreadId,
  val commandId: String,
  val messageId: MessageId,
  val sent: LaunchThread?,
  /** The draft lost its host while it held work. It follows no other until the user picks one. */
  val needsHost: Boolean = false,
  /** A host refused a launch of [threadId], so it may still have made that thread. */
  val tried: Boolean = false,
  /** A stored launch this build cannot read, exactly as it was found. */
  val unread: String? = null,
  val touchedAtMs: Long = 0,
) {
  /** Whether the user chose how it runs. Where it runs and its model are remembered for the next draft instead. */
  val hasPicks: Boolean
    get() = runtime != null || plan != null || workspace != null || base != null
}

/** The shortest end of [path] no other of [paths] ends in, or all of it. */
internal fun folderOf(path: String, paths: List<String>): String {
  fun parts(each: String) = each.split('/', '\\').filter { it.isNotEmpty() }
  val own = parts(path)
  val others = paths.filter { it != path }.map(::parts)
  for (count in 1..own.size) {
    val end = own.takeLast(count)
    if (others.none { it.takeLast(count) == end }) return end.joinToString("/")
  }
  return path
}

/** One host's projects ordered by their latest thread, read once per shell. */
internal class ShellIndex(
  val projects: List<Project>,
  private val listedThreads: Set<String>,
  private val repoProjects: Set<String>,
  private val settledCounts: Map<String, Int>,
) {
  fun isRepository(project: ProjectId): Boolean = project.value in repoProjects

  /** True when [project] has any thread, listed or only counted among the older settled ones. */
  fun hasThreads(project: ProjectId): Boolean = project.value in listedThreads || (settledCounts[project.value] ?: 0) > 0

  @Volatile private var held: Pair<String?, List<ProjectChoice>>? = null

  /** The project choices, the same list for as long as the shell and [scratchRoot] stay the same. */
  fun choices(scratchRoot: String?): List<ProjectChoice> = held?.takeIf { it.first == scratchRoot }?.second ?: choicesOf(scratchRoot).also { held = scratchRoot to it }

  private fun choicesOf(scratchRoot: String?): List<ProjectChoice> {
    val out = ArrayList<ProjectChoice>(projects.size + 1)
    val alike = projects.groupBy { it.title }.filterValues { it.size > 1 }
    val scratch = scratchRoot?.let(::pathKey)?.takeIf { it.isNotEmpty() }
    var hasScratch = false
    for (project in projects) {
      val isScratch = scratch != null && pathKey(project.workspaceRoot) == scratch
      hasScratch = hasScratch || isScratch
      out += ProjectChoice(ProjectPick.Existing(project.id), project.title, project.workspaceRoot, isScratch, alike[project.title]?.let { folderOf(project.workspaceRoot, it.map(Project::workspaceRoot)) })
    }
    if (!hasScratch && scratch != null) out += ProjectChoice(ProjectPick.Scratch, "Scratch", null, isScratch = true)
    return out
  }

  private fun pathKey(value: String): String {
    val path = value.trim()
    if (path.startsWith('/')) return if (path.endsWith('/')) path.trimEnd('/').ifEmpty { path } else path
    val drive = path.length >= 2 && path[0].isLetter() && path[1] == ':' && (path.length == 2 || path[2] == '/' || path[2] == '\\')
    if (drive || path.startsWith("\\\\")) {
      val windows = path.replace('/', '\\').lowercase()
      val trimmed = windows.trimEnd('\\').ifEmpty { windows }
      return if (drive && trimmed.length == 2 && windows.length > 2) trimmed + '\\' else trimmed
    }
    return path.trimEnd('/', '\\').ifEmpty { path }
  }

  companion object {
    val Empty = ShellIndex(emptyList(), emptySet(), emptySet(), emptyMap())

    fun of(shell: ShellState): ShellIndex {
      val projectCount = shell.projects.size
      val latestByProject = HashMap<String, ThreadSummary>((projectCount * 4 / 3 + 2).coerceAtLeast(16))
      shell.threads.forEach { thread ->
        if (thread.archivedAt.isPresent || thread.deletedAt.isPresent) return@forEach
        val pid = thread.projectId.value
        val held = latestByProject[pid]
        if (held == null || thread.updatedAt.epochMs > held.updatedAt.epochMs) latestByProject[pid] = thread
      }
      val settledCounts = shell.olderSettled?.countsByProject.orEmpty()
      if (projectCount == 0) return ShellIndex(emptyList(), latestByProject.keys, emptySet(), settledCounts)
      val projects = arrayOfNulls<Project>(projectCount)
      val times = LongArray(projectCount)
      var repos: HashSet<String>? = null
      var i = 0
      shell.projects.forEach { project ->
        if (project.archivedAt.isPresent) return@forEach
        projects[i] = project
        val pid = project.id.value
        val threadMs = latestByProject[pid]?.updatedAt?.epochMs ?: Long.MIN_VALUE
        times[i] = maxOf(threadMs, project.updatedAt.epochMs)
        if (project.repositoryIdentity != null) {
          val set = repos ?: HashSet<String>(projectCount).also { repos = it }
          set.add(pid)
        }
        i++
      }
      if (i == 0) return ShellIndex(emptyList(), latestByProject.keys, emptySet(), settledCounts)
      sortDescending(projects, times, 0, i - 1)
      val ordered = ArrayList<Project>(i)
      for (k in 0 until i) ordered.add(projects[k]!!)
      return ShellIndex(ordered, latestByProject.keys, repos ?: emptySet(), settledCounts)
    }

    private fun sortDescending(projects: Array<Project?>, times: LongArray, lo: Int, hi: Int) {
      if (hi - lo <= 16) {
        for (i in lo + 1..hi) {
          val keyTime = times[i]
          val keyProject = projects[i]
          var j = i - 1
          while (j >= lo && times[j] < keyTime) {
            times[j + 1] = times[j]
            projects[j + 1] = projects[j]
            j--
          }
          times[j + 1] = keyTime
          projects[j + 1] = keyProject
        }
        return
      }
      val mid = (lo + hi) ushr 1
      val pivot = times[mid]
      var left = lo
      var right = hi
      while (left <= right) {
        while (times[left] > pivot) left++
        while (times[right] < pivot) right--
        if (left <= right) {
          val t = times[left]
          times[left] = times[right]
          times[right] = t
          val p = projects[left]
          projects[left] = projects[right]
          projects[right] = p
          left++
          right--
        }
      }
      if (lo < right) sortDescending(projects, times, lo, right)
      if (left < hi) sortDescending(projects, times, left, hi)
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
  val choices: List<ProjectChoice>,
  /** The host's providers as the project sees them. */
  val providers: List<ProviderFacts>,
  val provider: ProviderFacts?,
  val runtimes: List<RuntimeMode>,
  val workspaces: List<WorkspaceMode>,
  /** Choices the user holds that the host no longer offers. They are never swapped for another; Start waits for a new pick. */
  val unsupported: Set<StartBlocker>,
  /** The folder of the project an editable draft is for, when it has one worth asking its host about. */
  val root: String? = null,
  /** Whether the project's t3.json sets the workspace, since neither the project nor the host does. */
  val asksFile: Boolean = false,
  val workspaceDefault: WorkspaceDefault = WorkspaceDefault.Settled,
  val base: Base = Base(),
  val branches: List<Branch> = emptyList(),
  val hasMoreBranches: Boolean = false,
)

/** Where a new worktree starts. [asksRemote] is what the settings say; [fromRemote] is false too when there is no remote to ask. [blocker] is why there is no [name]. */
internal class Base(val name: String? = null, val asksRemote: Boolean = false, val fromRemote: Boolean = false, val blocker: StartBlocker? = null)

internal object NewThreadPresenter {
  private val ALL_RUNTIMES = listOf(RuntimeMode.ApprovalRequired, RuntimeMode.AutoAcceptEdits, RuntimeMode.Auto, RuntimeMode.FullAccess)
  private val LOCAL_ONLY = listOf(WorkspaceMode.Local)
  private val LOCAL_AND_WORKTREE = listOf(WorkspaceMode.Local, WorkspaceMode.NewWorktree)
  private val EMPTY_MESSAGE_ONLY = setOf(StartBlocker.EmptyMessage)
  private val NO_CONTENT_BLOCKERS = emptySet<StartBlocker>()
  private const val TITLE_LIMIT = 50
  private const val LINE_LIMIT = 160
  private const val ANTIGRAVITY = "antigravity"

  /** The draft's host. A held host that is gone is no host; only a draft that holds none, and lost none, follows the first online host. */
  fun hostOf(draft: Draft, hosts: List<EnvironmentModel>): EnvironmentModel? {
    val picked = draft.environment ?: return if (draft.needsHost) null else hosts.firstOrNull { it.link == LinkStatus.Online } ?: hosts.firstOrNull()
    return hosts.firstOrNull { it.id == picked }
  }

  /**
   * The draft as Start or a keystroke leaves it: [text], and once it is not blank the host and project [seen] showed, held
   * so the text stays where it was written. How it runs stays the user's picks or the host's current defaults.
   */
  fun edited(draft: Draft, seen: NewThreadModel, text: String): Draft {
    if (text.isBlank()) return draft.copy(text = text)
    val host = seen.host ?: return draft.copy(text = text)
    if (draft.environment != null && draft.environment != host) return draft.copy(text = text)
    return draft.copy(environment = host, project = draft.project ?: seen.project, text = text)
  }

  /** True when [seen] shows exactly the destination [resolved] would launch to. */
  fun shows(seen: NewThreadModel, resolved: Resolved): Boolean =
    seen.host == resolved.host?.id &&
      seen.project == resolved.project &&
      seen.model == resolved.model &&
      seen.runtime == resolved.runtime &&
      seen.plan == resolved.plan &&
      seen.workspace == resolved.workspace &&
      seen.base == resolved.base.name &&
      seen.baseFromRemote == resolved.base.fromRemote

  fun present(
    draft: Draft,
    phase: LaunchPhase,
    hosts: List<EnvironmentModel>,
    facts: HostFacts?,
    index: ShellIndex?,
    images: HeldImages,
    files: Map<ProjectId, ProjectRead<FileAnswer>> = emptyMap(),
    branches: Map<ProjectId, ProjectRead<BranchAnswer>> = emptyMap(),
  ): NewThreadModel = show(LaunchDraft.State(draft, phase), hosts, facts, resolve(draft, hosts, facts, index, files, branches), images, unsaved = false, screen = null)

  fun show(now: LaunchDraft.State, hosts: List<EnvironmentModel>, facts: HostFacts?, resolved: Resolved, images: HeldImages, unsaved: Boolean, screen: Any?): NewThreadModel {
    val draft = now.draft
    return NewThreadModel(
      hosts = hosts,
      host = resolved.host?.id,
      projects = resolved.choices,
      project = resolved.project,
      providers = resolved.providers,
      model = resolved.model,
      runtimes = resolved.runtimes,
      runtime = resolved.runtime,
      canPlan = resolved.provider?.offersPlanMode == true,
      plan = resolved.plan,
      workspaces = resolved.workspaces,
      workspace = resolved.workspace,
      workspaceDefault = resolved.workspaceDefault,
      base = resolved.base.name,
      baseFromRemote = resolved.base.fromRemote,
      branches = resolved.branches,
      hasMoreBranches = resolved.hasMoreBranches,
      text = draft.text,
      arrived = now.arrived,
      images = images.images,
      preparing = images.preparing,
      takesImages = facts?.abilities?.attachments == true,
      imagesUnread = images.stored == StoredRead.Failed,
      unsaved = unsaved,
      locked = draft.sent != null || draft.unread != null,
      phase = now.phase,
      blockers = blockersOf(draft, resolved, images, facts),
      factsLive = facts?.live == true,
      elsewhere = now.screen !== screen,
    )
  }

  fun canStart(draft: Draft, resolved: Resolved, images: HeldImages, facts: HostFacts?, phase: LaunchPhase): Boolean =
    !phase.holdsDraft && blockersOf(draft, resolved, images, facts).isEmpty()

  /** Why a launch of [draft] with [images] could not go to [resolved] now. A locked launch is judged by what it carries. */
  private fun blockersOf(draft: Draft, resolved: Resolved, held: HeldImages, facts: HostFacts?): Set<StartBlocker> {
    val sent = draft.sent
    if (sent != null) {
      val first = sent.initialMessage
      return blockers(resolved, empty = first == null || (first.text.isBlank() && CommandWire.attachmentList(first.attachments).isEmpty()), NO_CONTENT_BLOCKERS)
    }
    val images = held.images
    val contentBlockers =
      buildSet {
        if (draft.text.length > CommandWire.MAX_TEXT_CHARS && draft.text.trim().length > CommandWire.MAX_TEXT_CHARS) add(StartBlocker.MessageTooLong)
        if (images.isNotEmpty() && facts != null && !facts.abilities.attachments) add(StartBlocker.ImagesUnsupported)
        if (held.preparing > 0) add(StartBlocker.ImagesPreparing)
        if (held.stored == StoredRead.Reading) add(StartBlocker.ImagesLoading)
        if (images.size > ImageRules.MAX_PER_MESSAGE) add(StartBlocker.TooManyImages)
        if (!ImageRules.fitsOneMessage(images)) add(StartBlocker.ImagesTooLarge)
      }
    return blockers(resolved, empty = draft.text.isBlank() && images.isEmpty(), contentBlockers)
  }

  /**
   * What a launch would send. Each choice the draft leaves open follows the official app: access is the project's own
   * default, else the host's, within the administrator's limit; the model is the project's own default, else the host's,
   * else the one last picked on this device, never a legacy model; the workspace is the project's own default, else the
   * host's, else what [files], each project's t3.json, asks for; a new worktree starts from the repository's default branch in
   * [branches], else its current one, and a project counts as a repository until its host says otherwise. A thread already in the project never sets what the next
   * one starts with.
   */
  fun resolve(draft: Draft, hosts: List<EnvironmentModel>, facts: HostFacts?, index: ShellIndex?, files: Map<ProjectId, ProjectRead<FileAnswer>> = emptyMap(), branches: Map<ProjectId, ProjectRead<BranchAnswer>> = emptyMap()): Resolved {
    val host = hostOf(draft, hosts)
    val projectChoices = choices(index, facts)
    val sent = draft.sent
    val ceiling = facts?.maxRuntime
    if (sent != null) {
      val model = ModelPick(sent.modelSelection.instanceId.orEmpty(), sent.modelSelection.model)
      val project = ProjectPick.Existing(sent.projectId)
      val providers = providersIn(facts?.providers.orEmpty(), facts?.projectDefaults?.get(sent.projectId))
      val provider = providers.firstOrNull { it.instanceId == model.instanceId }
      return Resolved(
        host = host,
        project = project,
        model = model,
        runtime = runtimeOf(sent.runtimeMode),
        plan = sent.interactionMode == WireInteractionMode.Plan,
        workspace = if (sent.workspaceStrategy.type == WorkspaceKind.Worktree) WorkspaceMode.NewWorktree else WorkspaceMode.Local,
        choices = projectChoices,
        providers = providers,
        provider = provider,
        runtimes = runtimesOf(provider, ceiling),
        workspaces = if (index?.isRepository(sent.projectId) == true || sent.workspaceStrategy.type == WorkspaceKind.Worktree) LOCAL_AND_WORKTREE else LOCAL_ONLY,
        unsupported = emptySet(),
        base = sent.workspaceStrategy.let { Base(it.baseRef, it.startFromOrigin == true, it.startFromOrigin == true) },
        branches = listOfNotNull(sent.workspaceStrategy.baseRef?.let { Branch(it) }),
      )
    }
    val chosen = choiceOf(draft.project, projectChoices)
    val project = chosen?.pick
    val existing = (project as? ProjectPick.Existing)?.id
    val own = existing?.let { facts?.projectDefaults?.get(it) }
    val providers = providersIn(facts?.providers.orEmpty(), own)
    val model = modelOf(draft.model, draft.lastModel, providers, own, facts?.defaults)
    val provider = if (model != null) providers.firstOrNull { it.instanceId == model.instanceId } else null
    val runtimes = runtimesOf(provider, ceiling)
    val runtime = draft.runtime?.takeIf { it == RuntimeMode.Unknown || allows(ceiling, it) } ?: defaultRuntime(own?.runtimeMode ?: facts?.defaults?.runtimeMode, ceiling, offeredRuntimes(provider))
    val root = chosen?.path?.takeIf { existing != null && !chosen.isScratch && it.isNotEmpty() }
    val listed = existing?.let { branches[it] }?.takeIf { it.root == root }?.answer
    val mayBeRepository = root != null && listed != BranchAnswer.NoRepository
    val followsDefaults = draft.workspace == null && mayBeRepository
    val asksFile = followsDefaults && own?.worktree == null && facts?.defaults?.worktree == null
    val answer = if (followsDefaults) workspaceByDefault(existing, chosen?.path, own, facts, index, files) else FileAnswer.Local
    val workspace = draft.workspace ?: if (answer == FileAnswer.Worktree) WorkspaceMode.NewWorktree else WorkspaceMode.Local
    val workspaceDefault =
      when (answer) {
        FileAnswer.Reading -> WorkspaceDefault.Reading
        FileAnswer.Failed -> WorkspaceDefault.Unreadable
        FileAnswer.Local, FileAnswer.Worktree -> WorkspaceDefault.Settled
      }
    val knownRepository = mayBeRepository && (listed is BranchAnswer.Repository || index?.isRepository(existing!!) == true)
    val workspaces = if (knownRepository || (mayBeRepository && workspace == WorkspaceMode.NewWorktree)) LOCAL_AND_WORKTREE else LOCAL_ONLY
    val base = if (workspace == WorkspaceMode.NewWorktree && mayBeRepository) baseOf(draft.base, listed, own?.fromRemote ?: facts?.defaults?.fromRemote ?: true) else Base()
    val repository = listed as? BranchAnswer.Repository
    val offered = repository?.branches.orEmpty().let { all -> if (base.name == null || all.any { it.name == base.name }) all else listOf(Branch(base.name)) + all }
    val plan = draft.plan == true
    val unsupported = unsupportedOf(runtime in runtimes, !plan || provider == null || provider.offersPlanMode, workspace in workspaces)
    return Resolved(host, project, model, runtime, plan, workspace, projectChoices, providers, provider, runtimes, workspaces, unsupported, root, asksFile, workspaceDefault, base, offered, repository?.hasMore == true)
  }

  private fun baseOf(picked: String?, listed: BranchAnswer?, asksRemote: Boolean): Base {
    val repository = listed as? BranchAnswer.Repository
    val name = picked ?: repository?.base?.name
    val blocker =
      when {
        name != null -> null
        repository == null -> if (listed == BranchAnswer.Failed) StartBlocker.BranchesUnreadable else StartBlocker.BranchesReading
        repository.branches.isEmpty() -> StartBlocker.NoCommits
        else -> StartBlocker.NoBase
      }
    return Base(name, asksRemote, asksRemote && name != null && repository?.hasRemote != false, blocker)
  }

  private fun unsupportedOf(runtime: Boolean, plan: Boolean, workspace: Boolean): Set<StartBlocker> {
    if (runtime && plan && workspace) return emptySet()
    val out = HashSet<StartBlocker>(4)
    if (!runtime) out += StartBlocker.RuntimeUnsupported
    if (!plan) out += StartBlocker.PlanUnsupported
    if (!workspace) out += StartBlocker.WorkspaceUnsupported
    return out
  }

  /** The launch a tap sends now into [projectId], or null while there is no model, or neither text nor an image. */
  fun launchOf(draft: Draft, resolved: Resolved, projectId: ProjectId, attachments: List<AttachmentRef> = emptyList()): LaunchThread? {
    val model = resolved.model ?: return null
    val text = draft.text.trim()
    if (text.isEmpty() && attachments.isEmpty()) return null
    return LaunchThread(
      commandId = draft.commandId,
      projectId = projectId,
      title = if (text.isEmpty()) imagesTitle(attachments.size) else titleOf(text),
      modelSelection = WireModelPick(model = model.model, instanceId = model.instanceId),
      runtimeMode = wireRuntime(resolved.runtime),
      interactionMode = if (resolved.plan) WireInteractionMode.Plan else WireInteractionMode.Default,
      workspaceStrategy =
        if (resolved.workspace == WorkspaceMode.NewWorktree) LaunchWorkspace(WorkspaceKind.Worktree, baseRef = resolved.base.name, startFromOrigin = true.takeIf { resolved.base.asksRemote })
        else LaunchWorkspace(WorkspaceKind.Root),
      creationSource = CreationSource.Mobile,
      threadId = draft.threadId,
      generateTitle = true,
      initialMessage = LaunchMessage(text = text, attachments = CommandWire.attachments(attachments), messageId = draft.messageId),
    )
  }

  /** The first written line of [text], short enough for a row. */
  fun lineOf(text: String): String = text.lineSequence().firstOrNull { it.isNotBlank() }?.trim()?.take(LINE_LIMIT).orEmpty()

  fun titleOf(text: String): String {
    val line = text.trim().split(WHITESPACE).joinToString(" ")
    if (line.length <= TITLE_LIMIT) return line
    var end = TITLE_LIMIT
    if (line[end - 1].isHighSurrogate()) end--
    return line.substring(0, end).trimEnd() + "..."
  }

  /** The title of a thread whose first message is only images, as upstream's clients name it. */
  fun imagesTitle(count: Int): String = if (count == 1) "Attached image" else "Attached images"

  private val WHITESPACE = Regex("\\s+")

  private fun choices(index: ShellIndex?, facts: HostFacts?): List<ProjectChoice> = (index ?: ShellIndex.Empty).choices(facts?.scratchRoot)

  private fun choiceOf(picked: ProjectPick?, choices: List<ProjectChoice>): ProjectChoice? =
    when (picked) {
      null -> choices.firstOrNull()
      ProjectPick.Scratch -> choices.firstOrNull { it.isScratch }
      is ProjectPick.Existing -> choices.firstOrNull { it.pick == picked }
    }

  /** The providers as [own] project sees them: a project can turn a provider on or off for itself. */
  private fun providersIn(providers: List<ProviderFacts>, own: ProjectDefaults?): List<ProviderFacts> {
    val switches = own?.providers
    if (switches.isNullOrEmpty() || providers.none { (switches[it.instanceId] ?: it.enabled) != it.enabled }) return providers
    return providers.map { provider -> switches[provider.instanceId]?.takeIf { it != provider.enabled }?.let { provider.copy(enabled = it) } ?: provider }
  }

  private fun modelOf(picked: ModelPick?, last: ModelPick?, providers: List<ProviderFacts>, own: ProjectDefaults?, host: LaunchDefaults?): ModelPick? {
    if (picked != null) return offered(providers, picked.instanceId, picked.model, legacy = true)
    val ownNamed = own != null && own.setsModel && (own.instanceId == null || providers.any { it.instanceId == own.instanceId && it.enabled })
    val named = if (ownNamed) offered(providers, own?.instanceId, own?.model, legacy = false) else offered(providers, host?.instanceId, host?.model, legacy = false)
    return named
      ?: last?.let { offered(providers, it.instanceId, it.model, legacy = false) }
      ?: providers.firstNotNullOfOrNull { provider -> if (provider.usable) provider.models.firstOrNull { it.isDefault }?.let { ModelPick(provider.instanceId, it.slug) } else null }
      ?: providers.firstOrNull { it.usable && it.models.isNotEmpty() }?.let { ModelPick(it.instanceId, it.models.first().slug) }
  }

  /** [model] on [instanceId] when that provider can run it here. A legacy model can be picked but is never a default, except Antigravity's. */
  private fun offered(providers: List<ProviderFacts>, instanceId: String?, model: String?, legacy: Boolean): ModelPick? {
    if (instanceId == null || model == null) return null
    val provider = providers.firstOrNull { it.instanceId == instanceId && it.usable } ?: return null
    val facts = provider.modelFor(model) ?: return null
    return if (facts.isLegacy && !legacy && provider.driver != ANTIGRAVITY) null else ModelPick(instanceId, model)
  }

  private fun defaultRuntime(wanted: RuntimeMode?, ceiling: RuntimeMode?, offered: List<RuntimeMode>): RuntimeMode {
    val asked = wanted ?: RuntimeMode.FullAccess
    val supported = ALL_RUNTIMES.filter { it in offered }
    val compatible = if (asked in supported) asked else supported.firstOrNull() ?: asked
    if (allows(ceiling, compatible)) return compatible
    return supported.lastOrNull { allows(ceiling, it) } ?: ceiling ?: compatible
  }

  private fun allows(ceiling: RuntimeMode?, mode: RuntimeMode): Boolean = ceiling == null || rank(mode) <= rank(ceiling)

  private fun rank(mode: RuntimeMode): Int =
    when (mode) {
      RuntimeMode.ApprovalRequired -> 0
      RuntimeMode.AutoAcceptEdits -> 1
      RuntimeMode.Auto -> 2
      RuntimeMode.FullAccess -> 3
      RuntimeMode.Unknown -> Int.MAX_VALUE
    }

  /**
   * The project's own workspace default, else the host's, else its t3.json's, which is [FileAnswer.Reading] until its read for
   * [root] answers. A host default of a worktree leaves a project the host made in its new-projects folder local until its
   * first thread. Scratch is always local.
   */
  private fun workspaceByDefault(project: ProjectId?, root: String?, own: ProjectDefaults?, facts: HostFacts?, index: ShellIndex?, files: Map<ProjectId, ProjectRead<FileAnswer>>): FileAnswer {
    if (project == null || facts == null) return FileAnswer.Local
    own?.worktree?.let { return if (it) FileAnswer.Worktree else FileAnswer.Local }
    val host = facts.defaults.worktree
    if (host == null) {
      if (root.isNullOrEmpty()) return FileAnswer.Local
      return files[project]?.takeIf { it.root == root }?.answer ?: FileAnswer.Reading
    }
    if (!host) return FileAnswer.Local
    val newProjects = facts.newProjectsRoot
    if (newProjects == null || root == null || index == null || index.hasThreads(project)) return FileAnswer.Worktree
    return if (isDirectChild(newProjects, root)) FileAnswer.Local else FileAnswer.Worktree
  }

  private fun isDirectChild(parent: String, folder: String): Boolean {
    val windows = parent.length >= 2 && (parent[1] == ':' || parent.startsWith("\\\\"))
    val separator = if (windows) '\\' else '/'
    fun normal(path: String) = (if (windows) path.replace('/', '\\').lowercase() else path).trimEnd(separator)
    val prefix = normal(parent) + separator
    val child = normal(folder)
    return child.length > prefix.length && child.startsWith(prefix) && child.indexOf(separator, prefix.length) < 0
  }

  private fun runtimesOf(provider: ProviderFacts?, ceiling: RuntimeMode?): List<RuntimeMode> {
    val offered = offeredRuntimes(provider)
    return if (ceiling == null || ceiling == RuntimeMode.FullAccess || offered.all { allows(ceiling, it) }) offered else offered.filter { allows(ceiling, it) }
  }

  private fun offeredRuntimes(provider: ProviderFacts?): List<RuntimeMode> {
    val modes = provider?.runtimeModes
    if (modes == null || modes.isEmpty()) return ALL_RUNTIMES
    var hasUnknown = false
    for (mode in modes) {
      if (mode == RuntimeMode.Unknown) {
        hasUnknown = true
        break
      }
    }
    if (!hasUnknown) return modes
    return modes.filter { it != RuntimeMode.Unknown }.ifEmpty { ALL_RUNTIMES }
  }

  private fun blockers(resolved: Resolved, empty: Boolean, contentBlockers: Set<StartBlocker>): Set<StartBlocker> {
    val hostBlocker =
      when (resolved.host?.link) {
        null -> StartBlocker.NoHost
        LinkStatus.Offline, LinkStatus.Failed -> StartBlocker.HostOffline
        LinkStatus.NeedsPairing -> StartBlocker.NeedsPairing
        LinkStatus.Connecting, LinkStatus.Online -> null
      }
    val noProject = resolved.project == null
    val noModel = resolved.model == null
    val unsettled =
      when (resolved.workspaceDefault) {
        WorkspaceDefault.Settled -> null
        WorkspaceDefault.Reading -> StartBlocker.WorkspaceDefaultReading
        WorkspaceDefault.Unreadable -> StartBlocker.WorkspaceDefaultUnreadable
      }
    val noBase = resolved.base.blocker.takeIf { unsettled == null && StartBlocker.WorkspaceUnsupported !in resolved.unsupported }
    if (hostBlocker == null && !noProject && !noModel && unsettled == null && noBase == null && contentBlockers.isEmpty() && resolved.unsupported.isEmpty()) return if (empty) EMPTY_MESSAGE_ONLY else emptySet()
    val out = HashSet<StartBlocker>(resolved.unsupported)
    if (unsettled != null) out += unsettled
    if (noBase != null) out += noBase
    if (hostBlocker != null) out += hostBlocker
    if (noProject) out += StartBlocker.NoProject
    if (noModel) out += StartBlocker.NoModel
    out += contentBlockers
    if (empty) out += StartBlocker.EmptyMessage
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
