package dev.deepu.fast.core.projects

import dev.deepu.fast.core.Owner
import dev.deepu.fast.core.ProjectId
import dev.deepu.fast.core.present.*
import kotlin.random.Random
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*

data class AdminHost(
  val machine: AdminMachine,
  val projects: List<ProjectCheckout>,
  val sequence: Long? = null,
  val defaults: WorkspaceDefaults? = null,
  val overrides: Map<ProjectId, WorkspaceDefaults> = emptyMap(),
  val integrations: List<ForgeIntegration> = emptyList(),
  val prompt: DevicePrompt? = null,
  val busy: Boolean = false,
  val error: String? = null,
) {
  fun defaultsFor(project: ProjectId?) = project?.let { overrides[it] } ?: defaults
  val editable get() = machine.settingsWrite && machine.online && !busy && defaults != null
}

data class CheckoutFailure(val owner: Owner, val path: String, val reason: String)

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

private data class Edit(
  val owner: Owner,
  val project: ProjectCheckout,
  val change: ProjectChange,
  val sequence: Long?,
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
  private val model = MutableStateFlow(ProjectAdminState())
  val state = model.asStateFlow()
  private var visit: Job? = null
  private var page = AdminPage.Projects
  private val work = mutableMapOf<Owner, Job>()
  private var failed = emptyList<Edit>()

  fun open(page: AdminPage) {
    exit()
    this.page = page
    val lifetime = SupervisorJob(scope.coroutineContext[Job])
    visit = lifetime
    scope.launch(lifetime) {
      client.machines.collect { machines ->
        val old = state.value.hosts.associateBy { it.machine.owner }
        val owners = machines.map { it.owner }.toSet()
        for (owner in old.keys - owners) work.remove(owner)?.cancel()
        failed = failed.filter { it.owner in owners }
        val hosts = machines.map { machine ->
          val previous = old[machine.owner]
          if (!machine.online) work.remove(machine.owner)?.cancel()
          when {
            previous == null -> AdminHost(machine, if (page == AdminPage.Projects) client.cached(machine) else emptyList())
            !machine.online -> previous.copy(machine = machine, busy = false, prompt = null)
            else -> previous.copy(machine = machine)
          }
        }
        model.value = state.value.copy(hosts = hosts, failures = state.value.failures.filter { it.owner in owners })
        hosts.filter { it.machine.online && old[it.machine.owner]?.machine?.online != true }.forEach {
          refresh(it.machine.owner)
        }
      }
    }
  }

  fun exit() {
    visit?.cancel()
    visit = null
    work.clear()
    failed = emptyList()
    model.value = ProjectAdminState()
  }

  private fun host(owner: Owner) = state.value.hosts.find { it.machine.owner == owner }

  private fun update(owner: Owner, edit: (AdminHost) -> AdminHost) {
    model.value = state.value.copy(hosts = state.value.hosts.map { if (it.machine.owner == owner) edit(it) else it })
  }

  private fun run(owner: Owner, action: suspend (AdminMachine) -> Unit) {
    val lifetime = visit ?: return
    val host = host(owner) ?: return
    if (!host.machine.online || host.busy || state.value.changing) return
    update(owner) { it.copy(busy = true, error = null) }
    val job = scope.launch(lifetime, start = CoroutineStart.LAZY) {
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
    work[owner] = job
    job.start()
  }

  private suspend fun call(owner: Owner, method: String, input: String = "{}"): String {
    currentCoroutineContext().ensureActive()
    val response = client.request(owner, method, input)
    currentCoroutineContext().ensureActive()
    return response
  }

  fun refresh(owner: Owner) = run(owner) { machine ->
    if (page == AdminPage.Projects) {
      val json = call(owner, "orchestration.getArchivedShellSnapshot")
      val snapshot = withContext(decode) { readProjects(json, owner.env, machine.scratch) }
      update(owner) { it.copy(projects = snapshot.projects, sequence = snapshot.sequence) }
    }
    loadSettings(owner)
  }

  private suspend fun settings(owner: Owner): Fields {
    val raw = call(owner, "server.getSettings")
    return withContext(decode) { raw.fields() }
  }

  private suspend fun loadSettings(owner: Owner, updated: Fields? = null) {
    val fields = updated ?: settings(owner)
    val defaults = withContext(decode) {
      val overrides = if (page == AdminPage.SourceControl) emptyMap() else fields.child("projectSettingsOverrides")
      fields.defaults() to overrides.entries.associate { (id, entry) ->
        ProjectId(id) to fields.defaults(entry.fields())
      }
    }
    update(owner) { it.copy(defaults = defaults.first, overrides = defaults.second) }
    if (page == AdminPage.SourceControl) {
      val json = call(owner, "server.discoverSourceControl")
      val forges = withContext(decode) { fields.forges(json) }
      update(owner) { it.copy(integrations = forges) }
    }
  }

  fun change(members: Set<ProjectRef>, change: ProjectChange) {
    if (members.isEmpty() || change is ProjectChange.Rename && change.title.isBlank()) return
    val current = state.value
    val edits = current.projects.filter { it.ref in members }.map {
      val host = current.host(it.ref)
      Edit(host.machine.owner, it, change, host.sequence)
    }
    if (edits.size == members.size) applyEdits(edits)
  }

  fun retryFailed() = applyEdits(failed)

  private fun applyEdits(edits: List<Edit>) {
    val lifetime = visit ?: return
    if (edits.isEmpty() || state.value.changing || edits.any { host(it.owner)?.busy == true }) return
    model.value = state.value.copy(failures = emptyList(), changing = true)
    scope.launch(lifetime) {
      val errors = edits.groupBy { it.owner }.map { (owner, batch) ->
        async {
          batch.mapNotNull { edit ->
            try {
              val host = host(owner) ?: return@mapNotNull null
              if (!host.machine.online) throw AdminFailure("Offline")
              if (!host.machine.operate) throw AdminFailure("Permission required")
              val project = edit.project
              if (host.projects.none { it.ref == project.ref }) throw AdminFailure("Checkout changed")
              val payload = edit.change.payload(project.ref.projectId, edit.command, edit.sequence)
              val response = call(owner, "projects.mutate", payload)
              val result = readCheckout(response, owner.env, host.machine.scratch)
              require(result.ref == project.ref)
              update(owner) { current ->
                current.copy(projects = current.projects.mapNotNull {
                  when {
                    it.ref != project.ref -> it
                    edit.change == ProjectChange.Remove -> null
                    else -> result.copy(canonicalKey = result.canonicalKey ?: project.canonicalKey)
                  }
                })
              }
              null
            } catch (e: Exception) {
              edit to CheckoutFailure(owner, edit.project.workspacePath.orEmpty(), e.description())
            }
          }
        }
      }.awaitAll().flatten().filter { host(it.first.owner) != null }
      ensureActive()
      failed = errors.map { it.first }
      model.value = state.value.copy(changing = false, failures = errors.map { it.second })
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
