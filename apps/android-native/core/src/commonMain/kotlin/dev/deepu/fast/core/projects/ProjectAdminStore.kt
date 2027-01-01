package dev.deepu.fast.core.projects

import dev.deepu.fast.core.Owner
import dev.deepu.fast.core.ProjectId
import dev.deepu.fast.core.admin.elements
import dev.deepu.fast.core.wire.JsonWriter.quote
import dev.deepu.fast.core.present.*
import kotlin.random.Random
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit

data class AdminHost(
  val machine: AdminMachine,
  val projects: List<ProjectCheckout>,
  val sequence: Long? = null,
  val defaults: WorkspaceDefaults? = null,
  val overrides: Map<ProjectId, WorkspaceDefaults> = emptyMap(),
  val integrations: List<ForgeIntegration> = emptyList(),
  val prompt: DevicePrompt? = null,
  val busy: Boolean = false,
  val cloning: ProjectId? = null,
  val notice: String? = null,
  val error: String? = null,
) {
  fun defaultsFor(project: ProjectId?) = project?.let { overrides[it] } ?: defaults
  val editable get() = machine.settingsWrite && machine.online && !busy && defaults != null
  val hasClassifiedSnapshot get() = sequence != null && !machine.scratch.isNullOrBlank()
}

class CheckoutFailure internal constructor(internal val edit: Edit, val reason: String) {
  val owner get() = edit.owner
  val path get() = edit.project.workspacePath.orEmpty()
  val canRetry get() = edit.change != ProjectChange.Remove
}

private fun List<ProjectCheckout>.withoutScratch(scratch: String?): List<ProjectCheckout> {
  val root = scratch?.trim()?.takeIf { it.isNotEmpty() } ?: return this
  val unix = root.trimEnd('/').ifEmpty { "/" }
  val windows = root.replace('\\', '/').trimEnd('/')
  return filterNot { it.workspacePath.equals(if (it.windows) windows else unix, ignoreCase = it.windows) }
}

data class ProjectAdminState(
  val hosts: List<AdminHost> = emptyList(),
  val failures: List<CheckoutFailure> = emptyList(),
  val changing: Boolean = false,
) {
  val projects = hosts.flatMap { it.projects }
  val groups = logicalProjectScopes(projects, emptyList()).sortedByDescending { it.pinned }
  fun host(ref: ProjectRef) = hosts.first { it.machine.owner.env == ref.environmentId }
}

enum class AdminPage { Projects, SourceControl }

internal data class Edit(
  val owner: Owner,
  val project: ProjectCheckout,
  val change: ProjectChange,
  val command: String = Random.nextBytes(16).toHexString(),
)

private fun Exception.description(): String = when (this) {
  is CancellationException -> throw this
  is AdminFailure -> reason
  else -> "Could not read the host response"
}

class ProjectAdminStore(
  private val scope: CoroutineScope,
  private val client: ProjectAdminClient,
  private val decode: CoroutineDispatcher = Dispatchers.Default,
) {
  private val live = client as? LiveAdminClient
  private fun initial(machine: AdminMachine): AdminHost {
    val saved = live?.registry?.snapshots(machine.owner)?.projects?.value
    val defaults = live?.registry?.facts?.value?.get(machine.owner.env)?.workspaceDefaults
    return saved?.copy(machine = machine, busy = machine.online)
      ?: AdminHost(machine, client.cached(machine).withoutScratch(machine.scratch), defaults = defaults, busy = machine.online)
  }
  private val model = MutableStateFlow(ProjectAdminState(hosts = live?.machines().orEmpty().map(::initial)))
  val state = model.asStateFlow()
  private var visit: Job? = null
  private var page = AdminPage.Projects
  private val work = mutableMapOf<Owner, Job>()
  private val cloneJobs = mutableMapOf<Owner, Job>()
  private val pendingRefresh = mutableSetOf<Owner>()

  fun open(page: AdminPage): Job {
    visit?.let(::exit)
    this.page = page
    val lifetime = SupervisorJob(scope.coroutineContext[Job])
    visit = lifetime
    var first = true
    scope.launch(lifetime) {
      client.machines.collect { machines ->
        val online = machines.filter { it.online }.mapTo(mutableSetOf()) { it.owner }
        val connected = online.filter { first || host(it)?.machine?.online != true }
        pendingRefresh.retainAll(online)
        for (owner in cloneJobs.keys - online) cloneJobs.remove(owner)?.cancel()
        for (owner in work.keys - online) work.remove(owner)?.cancel()
        model.update { current ->
          val previous = current.hosts.associateBy { it.machine.owner }
          val hosts = machines.map { machine ->
            val host = previous[machine.owner]
            if (live != null && (first || host == null)) initial(machine).copy(busy = false)
            else if (host == null) {
              val cached = if (page == AdminPage.Projects) client.cached(machine) else emptyList()
              AdminHost(machine, cached.withoutScratch(machine.scratch))
            } else {
              val scratch = machine.scratch?.takeIf { machine.online && it.isNotBlank() }
              host.copy(
                machine = machine.copy(scratch = scratch),
                projects = if (scratch == host.machine.scratch) host.projects else host.projects.withoutScratch(scratch),
                busy = machine.online && host.busy,
                cloning = host.cloning?.takeIf { machine.online },
                notice = host.notice.takeIf { machine.online || host.cloning == null },
                prompt = host.prompt?.takeIf { machine.online },
              )
            }
          }
          current.copy(hosts = hosts, failures = current.failures.filter { it.edit.existsOn(hosts) })
        }
        first = false
        connected.forEach(::refresh)
      }
    }
    return lifetime
  }

  fun exit(token: Job) {
    if (visit !== token) return
    visit = null
    token.cancel()
    work.clear()
    cloneJobs.clear()
    pendingRefresh.clear()
    model.update { ProjectAdminState(hosts = live?.machines().orEmpty().map(::initial)) }
  }

  private fun Edit.existsOn(hosts: List<AdminHost>) =
    hosts.any { it.machine.owner == owner && it.projects.any { row -> row.ref == project.ref } }

  private fun host(owner: Owner) = state.value.hosts.find { it.machine.owner == owner }

  private fun update(owner: Owner, edit: (AdminHost) -> AdminHost) {
    model.update { current ->
      current.copy(hosts = current.hosts.map { if (it.machine.owner == owner) edit(it) else it })
    }
    val host = host(owner) ?: return
    if (!host.busy && host.error == null && host.machine.online && host.cloning == null && host.prompt == null) {
      live?.registry?.snapshots(owner)?.projects?.value = host.copy(notice = null)
    }
  }

  private fun run(owner: Owner, action: suspend (AdminMachine) -> Unit): Job? {
    val lifetime = visit ?: return null
    val host = host(owner) ?: return null
    if (!host.machine.online || host.busy || state.value.changing) return null
    update(owner) { it.copy(busy = true, error = null) }
    return scope.launch(lifetime, start = CoroutineStart.UNDISPATCHED) {
      work[owner] = coroutineContext.job
      try {
        action(host.machine)
      } catch (e: Exception) {
        val reason = e.description()
        if (isActive) update(owner) { it.copy(error = reason) }
      } finally {
        if (work[owner] === coroutineContext[Job]) {
          work.remove(owner)
          update(owner) { it.copy(busy = false, prompt = null) }
        }
      }
    }
  }

  private suspend fun call(owner: Owner, method: String, input: String = "{}"): String {
    currentCoroutineContext().ensureActive()
    val response = client.request(owner, method, input)
    currentCoroutineContext().ensureActive()
    return response
  }

  fun refresh(owner: Owner) {
    if (state.value.changing) {
      pendingRefresh.add(owner)
      return
    }
    run(owner) { machine ->
      if (page == AdminPage.Projects) {
        val json = call(owner, "orchestration.getArchivedShellSnapshot")
        val snapshot = withContext(decode) { readProjects(json, owner.env, machine.scratch) }
        update(owner) {
          val projects = if (machine.scratch == it.machine.scratch) snapshot.projects
            else snapshot.projects.withoutScratch(it.machine.scratch)
          it.copy(projects = projects, sequence = snapshot.sequence)
        }
      }
      loadSettings(owner)
    }
  }

  private suspend fun settings(owner: Owner): Fields {
    val raw = call(owner, "server.getSettings")
    return withContext(decode) { raw.fields() }
  }

  private suspend fun loadSettings(owner: Owner, updated: Fields? = null) {
    val fields = updated ?: settings(owner)
    val defaults = withContext(decode) {
      val overrides = if (page == AdminPage.SourceControl) emptyMap() else fields.child("projectSettingsOverrides")
      fields.defaults() to buildMap {
        for ((id, entry) in overrides) {
          if (entry != "null") put(ProjectId(id), fields.defaults(entry.fields()))
        }
      }
    }
    update(owner) { it.copy(defaults = defaults.first, overrides = defaults.second) }
    if (page == AdminPage.SourceControl) {
      val json = call(owner, "server.discoverSourceControl")
      val forges = withContext(decode) { fields.forges(json) }
      update(owner) { it.copy(integrations = forges) }
    }
  }

  suspend fun browse(owner: Owner, path: String): FolderListing {
    fun canBrowse() = host(owner)?.machine?.let { it.online && it.filesRead } == true
    if (!canBrowse()) throw AdminFailure("Folder access required")
    val partial = path.trim().ifEmpty { "~/" }
    require(validHostPath(partial, host(owner)?.machine))
    val raw = call(owner, "filesystem.browse", mapOf("partialPath" to quote(partial)).json())
    val listing = withContext(decode) { readFolders(raw) }
    if (!canBrowse()) throw AdminFailure("Connection changed")
    return listing
  }

  fun add(owner: Owner, input: AddProject, onAdded: (ProjectRef) -> Unit = {}) = run(owner) { machine ->
    input.problem(machine)?.let { throw AdminFailure(it) }
    val id = projectId()
    val (method, payload) = input.request(id)
    val response = call(owner, method, payload)
    val (project, notice) = withContext(decode) {
      val fields = if (input is AddProject.Folder) emptyMap() else response.fields()
      val project = when (input) {
        is AddProject.Folder -> readCheckout(response, owner.env, machine.scratch).also { require(it.ref.projectId == id) }
        else -> {
          val root = fields.required(if (input is AddProject.Clone) "cwd" else "workspaceRoot")
          val title = if (input is AddProject.New) input.name.trim() else folderName(root)
          readCheckout(mapOf("id" to quote(fields.required("projectId")), "title" to quote(title), "workspaceRoot" to quote(root)).json(),
            owner.env, machine.scratch)
        }
      }
      if (project.isScratch) throw AdminFailure("Choose a folder outside the scratch workspace")
      val notice = when {
        input is AddProject.Clone -> "Cloning ${project.title}…"
        fields.text("commitError") != null -> "Project created, but the first commit failed."
        else -> null
      }
      project to notice
    }
    currentCoroutineContext().ensureActive()
    update(owner) { host ->
      host.copy(
        projects = host.projects.filterNot { it.ref == project.ref } + project,
        cloning = if (input is AddProject.Clone) project.ref.projectId else host.cloning,
        notice = notice ?: host.notice.takeIf { host.cloning != null },
      )
    }
    onAdded(project.ref)
    if (input is AddProject.Clone) followClone(owner, project)
  }

  private fun followClone(owner: Owner, project: ProjectCheckout) {
    val lifetime = visit ?: return
    cloneJobs.remove(owner)?.cancel()
    val job = scope.launch(lifetime, start = CoroutineStart.LAZY) {
      val phase = client.clones(owner).map { snapshot ->
        snapshot.elements().firstNotNullOfOrNull { raw ->
          val fields = raw.fields()
          if (fields.text("projectId") == project.ref.projectId.value) fields.text("phase") else null
        }
      }.flowOn(decode).catch { emit(null) }.firstOrNull { it != "running" }
      ensureActive()
      cloneJobs.remove(owner)
      update(owner) { host ->
        if (host.cloning != project.ref.projectId) return@update host
        host.copy(cloning = null, notice = when (phase) {
          "done" -> null
          "failed" -> "Clone failed. Check the URL and host credentials, then clone again."
          "cancelled" -> "Clone cancelled."
          else -> "Clone started. Check its status on the computer."
        })
      }
    }
    cloneJobs[owner] = job
    job.start()
  }

  fun change(members: Set<ProjectRef>, change: ProjectChange) {
    if (members.isEmpty() || change is ProjectChange.Rename && change.title.isBlank()) return
    val current = state.value
    val edits = current.projects.filter { it.ref in members }.map {
      val host = current.host(it.ref)
      if (change == ProjectChange.Remove && !host.hasClassifiedSnapshot) return
      Edit(host.machine.owner, it, change)
    }
    if (edits.size == members.size) applyEdits(edits)
  }

  fun retryFailed() = applyEdits(state.value.failures.filter { it.canRetry }.map { it.edit })

  private fun applyEdits(edits: List<Edit>) {
    val lifetime = visit ?: return
    if (edits.isEmpty() || state.value.changing || edits.any { host(it.owner)?.busy == true }) return
    scope.launch(lifetime, start = CoroutineStart.UNDISPATCHED) {
      try {
        model.update { it.copy(changing = true) }
        val limit = Semaphore(4)
        val errors = coroutineScope {
          edits.groupBy { it.owner }.values.map { batch ->
            async { limit.withPermit { batch.mapNotNull { applyEdit(it) } } }
          }.awaitAll().flatten()
        }
        ensureActive()
        model.update { current ->
          val remaining = current.failures.filterNot { failure ->
            edits.any { it.project.ref == failure.edit.project.ref && it.change::class == failure.edit.change::class }
          }
          current.copy(failures = (remaining + errors).filter { it.edit.existsOn(current.hosts) })
        }
      } finally {
        if (visit === lifetime) {
          model.update { it.copy(changing = false) }
          val pending = pendingRefresh.toList()
          pendingRefresh.clear()
          pending.forEach(::refresh)
        }
      }
    }
  }

  private suspend fun applyEdit(edit: Edit): CheckoutFailure? {
    val (owner, project, change, command) = edit
    val host = host(owner) ?: return null
    return try {
      if (!host.machine.online) throw AdminFailure("Offline")
      if (!host.machine.operate) throw AdminFailure("Permission required")
      if (host.projects.none { it.ref == project.ref }) throw AdminFailure("Checkout changed")
      if (change == ProjectChange.Remove && !host.hasClassifiedSnapshot) throw AdminFailure("Scratch root unknown")
      val payload = change.payload(project.ref.projectId, command)
      val response = call(owner, "projects.mutate", payload)
      val scratch = host(owner)?.machine?.scratch
      val result = withContext(decode) { readCheckout(response, owner.env, scratch) }
      require(result.ref == project.ref)
      update(owner) { current ->
        current.copy(projects = current.projects.mapNotNull {
          when {
            it.ref != project.ref -> it
            change == ProjectChange.Remove || result.isScratch -> null
            else -> result.copy(canonicalKey = result.canonicalKey ?: it.canonicalKey)
          }
        })
      }
      null
    } catch (e: Exception) {
      CheckoutFailure(edit, e.description())
    }
  }

  fun save(owner: Owner, project: ProjectId?, before: WorkspaceDefaults, after: WorkspaceDefaults?) = run(owner) { machine ->
    require(machine.settingsWrite && (project == null || host(owner)?.projects?.any { it.ref.projectId == project } == true))
    val latest = settings(owner)
    val patch = withContext(decode) { latest.defaultsPatch(project, before, after) }
    val response = call(owner, "server.updateSettings", patch)
    loadSettings(owner, withContext(decode) { response.fields() })
  }

  fun signIn(owner: Owner, key: ForgeKey) = run(owner) { machine ->
    require(machine.settingsWrite && host(owner)?.integrations?.any { it.key == key && it.canSignIn && !it.signedIn } == true)
    val input = key.payload()
    var finished = false
    try {
      val prompt = key.prompt(call(owner, "sourceControl.signInStart", input))
      update(owner) { it.copy(prompt = prompt) }
      call(owner, "sourceControl.signInWait", input).fields().required("account")
      finished = true
      update(owner) { it.copy(prompt = null) }
      loadSettings(owner)
    } finally {
      if (!finished && !currentCoroutineContext().isActive) withContext(NonCancellable) {
        withTimeoutOrNull(3000) { runCatching { client.request(owner, "sourceControl.signInCancel", input) } }
      }
    }
  }

  fun cancelSignIn(owner: Owner) {
    if (host(owner)?.prompt != null) work[owner]?.cancel()
  }

  fun disconnect(owner: Owner, key: ForgeKey, token: Boolean = false) = run(owner) { machine ->
    require(machine.settingsWrite)
    val latest = settings(owner)
    val patch = withContext(decode) { latest.disconnectPatch(key, token) }
    call(owner, "server.updateSettings", patch)
    loadSettings(owner)
  }
}
