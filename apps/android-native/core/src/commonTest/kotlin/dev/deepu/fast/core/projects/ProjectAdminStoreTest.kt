package dev.deepu.fast.core.projects

import dev.deepu.fast.core.EnvironmentId
import dev.deepu.fast.core.Owner
import dev.deepu.fast.core.ProjectId
import dev.deepu.fast.core.domain.ModelSelection
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.*
import kotlinx.serialization.json.*
import kotlin.test.*

@OptIn(ExperimentalCoroutinesApi::class)
class ProjectAdminStoreTest {
  private val laptop = Owner(EnvironmentId("laptop"), 1)
  private val desktop = Owner(EnvironmentId("desktop"), 2)
  private val id = ProjectId("garden")
  private val hosts = listOf(laptop, desktop).map { AdminMachine(it, it.env.value, true, true, true, scratch = "/scratch") }
  private val calls = mutableListOf<Triple<Owner, String, String>>()
  private var failed: Owner? = null
  private var mutation: CompletableDeferred<Unit>? = null
  private var signIn = CompletableDeferred<Unit>()
  private val machineList = MutableStateFlow(hosts)
  private val project = """{"id":"garden","workspaceRoot":"/garden","title":"Garden","repositoryIdentity":{"canonicalKey":"garden/repo"}}"""
  private var settings = """{"sourceControlHosts":{"github":{"signIns":{"company":"redacted"}}},
    "projectSettingsOverrides":{"garden":{"future":42,"defaultRuntimeMode":"auto"}}}"""
  private val github = ForgeKey("github", "github.com")
  private val discovery = """{"sourceControlProviders":[{"kind":"github","label":"GitHub","appSignIn":true,
    "status":"available","auth":{"status":"authenticated","account":{"_tag":"Some","value":"pat"},"host":{"_tag":"Some","value":"github.com"}}},
    {"kind":"gitlab","label":"GitLab","auth":{"status":"unauthenticated","account":{"_tag":"None"}}}]}"""

  private val client = object : ProjectAdminClient {
    override val machines = machineList
    override suspend fun request(owner: Owner, method: String, payload: String): String {
      calls.add(Triple(owner, method, payload))
      val fields = Json.parseToJsonElement(payload).jsonObject
      return when (method) {
        "orchestration.getArchivedShellSnapshot" -> """{"projects":[$project],"snapshotSequence":89,"threads":[]}"""
        "projects.mutate" -> {
          mutation?.await()
          if (owner == failed) throw AdminFailure("Declined")
          val row = project.fields().toMutableMap()
          fields["title"]?.let { row["title"] = it.toString() }
          for (key in listOf("archived", "pinned")) {
            if (fields[key]?.jsonPrimitive?.boolean == true) row[key + "At"] = "\"2026-03-01T00:00:00.000Z\""
          }
          row.json()
        }
        "server.getSettings" -> settings
        "server.updateSettings" -> {
          settings = (settings.fields() + fields.getValue("patch").toString().fields()).json()
          settings
        }
        "server.discoverSourceControl" -> discovery
        "sourceControl.signInStart" -> """{"userCode":"ABC-123","verificationUri":"https://github.com/login/device","expiresAt":1900000000000}"""
        "sourceControl.signInWait" -> {
          signIn.await()
          settings = settings.replace("\"company\"", "\"github.com\":\"saved\",\"company\"")
          """{"account":"pat"}"""
        }
        "sourceControl.signInCancel" -> "null"
        else -> error(method)
      }
    }
  }

  private fun TestScope.store(page: AdminPage = AdminPage.Projects): ProjectAdminStore {
    val store = ProjectAdminStore(backgroundScope, client, StandardTestDispatcher(testScheduler))
    assertTrue(calls.isEmpty())
    store.open(page)
    runCurrent()
    return store
  }

  @Test fun renameRetriesOnlyTheFailedCheckoutUsingItsCommandId() = runTest {
    val store = store()
    val group = store.state.value.groups.single()
    assertEquals(2, group.members.size)
    failed = desktop
    store.change(group.members, ProjectChange.Rename("  A \"garden\"  "))
    runCurrent()
    assertEquals(desktop, store.state.value.failures.single().owner)
    assertEquals("A \"garden\"", store.state.value.hosts.first().projects.single().title)
    failed = null
    store.retryFailed()
    runCurrent()
    val writes = calls.filter { it.second == "projects.mutate" }
    assertEquals(listOf(laptop, desktop, desktop), writes.map { it.first })
    assertEquals(writes[1], writes[2])
    assertEquals("A \"garden\"", store.state.value.groups.single().title)
    assertTrue(store.state.value.failures.isEmpty())
    assertTrue(calls.none { it.second == "server.discoverSourceControl" })
  }

  @Test fun archivePreservesHistoryAndRemovalUsesOnlyDeleteContractFields() = runTest {
    val store = store()
    fun change(change: ProjectChange) {
      store.change(store.state.value.groups.single().members, change)
      runCurrent()
    }
    for (value in listOf(true, false)) {
      change(ProjectChange.Pin(value))
      assertEquals(value, store.state.value.groups.single().pinned)
      change(ProjectChange.Archive(value))
      assertEquals(!value, store.state.value.groups.single().hasNonArchived)
      assertEquals("project.update", calls.last().third.fields().text("type"))
    }
    store.change(setOf(store.state.value.projects.first().ref), ProjectChange.Remove)
    runCurrent()
    assertEquals(1, store.state.value.projects.size)
    val deletion = calls.last().third.fields()
    assertEquals("project.delete", deletion.text("type"))
    assertEquals(setOf("commandId", "projectId", "type", "force"), deletion.keys)
    assertEquals("true", deletion["force"])
    change(ProjectChange.Remove)
    assertTrue(store.state.value.groups.isEmpty())
  }

  @Test fun failedRemovalRequiresANewConfirmation() = runTest {
    val store = store()
    val checkout = setOf(store.state.value.projects.first().ref)
    failed = laptop
    store.change(checkout, ProjectChange.Remove)
    runCurrent()
    assertEquals(laptop, store.state.value.failures.single().owner)
    failed = null
    store.retryFailed()
    runCurrent()
    assertEquals(1, calls.count { it.second == "projects.mutate" })
    store.change(checkout, ProjectChange.Remove)
    runCurrent()
    assertTrue(store.state.value.failures.isEmpty())
    assertNotEquals(calls.filter { it.second == "projects.mutate" }.first().third, calls.last().third)
  }

  @Test fun removalWaitsForEveryHostsScratchRoot() = runTest {
    machineList.value = listOf(hosts.first(), hosts.last().copy(scratch = null))
    val store = store()
    val members = store.state.value.groups.single().members
    fun remove() {
      store.change(members, ProjectChange.Remove)
      runCurrent()
    }
    remove()
    assertTrue(calls.none { it.second == "projects.mutate" })
    machineList.value = listOf(hosts.first(), hosts.last().copy(scratch = " "))
    runCurrent()
    remove()
    assertTrue(calls.none { it.second == "projects.mutate" })
    machineList.value = hosts
    runCurrent()
    remove()
    assertEquals(listOf(laptop, desktop), calls.filter { it.second == "projects.mutate" }.map { it.first })
    assertTrue(store.state.value.projects.isEmpty())
  }

  @Test fun reconnectRequiresFreshScratchConfirmationBeforeRemoval() = runTest {
    val store = store()
    val members = store.state.value.groups.single().members
    assertTrue(store.state.value.hosts.last().hasClassifiedSnapshot)
    machineList.value = listOf(hosts.first(), hosts.last().copy(online = false))
    runCurrent()
    assertFalse(store.state.value.hosts.last().hasClassifiedSnapshot)
    machineList.value = listOf(hosts.first(), hosts.last().copy(scratch = null))
    runCurrent()
    assertFalse(store.state.value.hosts.last().hasClassifiedSnapshot)
    store.change(members, ProjectChange.Remove)
    runCurrent()
    assertTrue(calls.none { it.second == "projects.mutate" })
    machineList.value = hosts
    runCurrent()
    store.change(members, ProjectChange.Remove)
    runCurrent()
    assertEquals(listOf(laptop, desktop), calls.filter { it.second == "projects.mutate" }.map { it.first })
  }

  @Test fun queuedRemovalFailsWhenFifthMachineReconnectsWithoutScratchRoot() = runTest {
    val machines = List(5) { hosts.first().copy(owner = Owner(EnvironmentId("host$it"), 1)) }
    val firstFour = machines.take(4)
    val fifth = machines.last()
    machineList.value = machines
    val store = store()
    mutation = CompletableDeferred()
    store.change(store.state.value.groups.single().members, ProjectChange.Remove)
    runCurrent()
    fun writes() = calls.filter { it.second == "projects.mutate" }.map { it.first }
    assertEquals(firstFour.map { it.owner }, writes())
    machineList.value = firstFour + fifth.copy(online = false)
    runCurrent()
    machineList.value = firstFour + fifth.copy(scratch = null)
    runCurrent()
    mutation!!.complete(Unit)
    runCurrent()
    assertEquals(firstFour.map { it.owner }, writes())
    assertEquals(fifth.owner, store.state.value.failures.single().owner)
  }

  @Test fun lateScratchRootRevokesAnAlreadyVisibleCheckout() = runTest {
    machineList.value = listOf(hosts.first().copy(scratch = null), hosts.last())
    val store = store()
    val ref = store.state.value.projects.first().ref
    machineList.value = listOf(hosts.first().copy(scratch = "/garden/"), hosts.last())
    runCurrent()
    store.change(setOf(ref), ProjectChange.Remove)
    runCurrent()
    assertTrue(calls.none { it.second == "projects.mutate" })
    assertEquals(desktop.env, store.state.value.projects.single().ref.environmentId)
  }

  @Test fun pinningDoesNotDiscardAFailedRename() = runTest {
    val store = store()
    val members = store.state.value.groups.single().members
    failed = desktop
    store.change(members, ProjectChange.Rename("Bloom"))
    runCurrent()
    val rename = calls.last()
    failed = null
    store.change(members, ProjectChange.Pin(true))
    runCurrent()
    assertEquals(desktop, store.state.value.failures.single().owner)
    store.retryFailed()
    runCurrent()
    assertEquals(rename, calls.last())
    assertTrue(store.state.value.failures.isEmpty())
  }

  @Test fun reconnectRefreshesAfterAnInFlightMutation() = runTest {
    val store = store()
    mutation = CompletableDeferred()
    store.change(setOf(store.state.value.projects.first().ref), ProjectChange.Pin(true))
    runCurrent()
    machineList.value = listOf(hosts.first(), hosts.last().copy(online = false))
    runCurrent()
    machineList.value = hosts
    runCurrent()
    fun reads() = calls.filter { it.first == desktop }.map { it.second }
    val refresh = listOf("orchestration.getArchivedShellSnapshot", "server.getSettings")
    assertEquals(refresh, reads())
    mutation!!.complete(Unit)
    runCurrent()
    assertEquals(refresh + refresh, reads())
    assertFalse(store.state.value.changing)
  }

  @Test fun atMostFourMachinesMutateAtOnce() = runTest {
    machineList.value = List(7) { hosts.first().copy(owner = Owner(EnvironmentId("host$it"), 1)) }
    val store = store()
    mutation = CompletableDeferred()
    store.change(store.state.value.groups.single().members, ProjectChange.Pin(true))
    runCurrent()
    assertEquals(4, calls.count { it.second == "projects.mutate" })
    mutation!!.complete(Unit)
    runCurrent()
    assertEquals(7, calls.count { it.second == "projects.mutate" })
    assertTrue(store.state.value.projects.all { it.pinned })
  }

  @Test fun removedOverridesCanBeReadAndRecreated() = runTest {
    settings = """{"projectSettingsOverrides":{"garden":null,"other":{"defaultRuntimeMode":"auto"}}}"""
    val store = store()
    fun host() = store.state.value.hosts.first()
    assertEquals(setOf(ProjectId("other")), host().overrides.keys)
    val before = assertNotNull(host().defaultsFor(id))
    val after = before.copy(permission = PermissionMode.Ask)
    store.save(laptop, id, before, after)
    runCurrent()
    assertEquals(after, host().defaultsFor(id))
    assertTrue("""{"sourceControlHosts":null}""".fields().child("sourceControlHosts").isEmpty())
  }

  @Test fun replacingTheGrantInvalidatesFailedWork() = runTest {
    val store = store()
    failed = laptop
    store.change(store.state.value.groups.single().members, ProjectChange.Pin(true))
    runCurrent()
    machineList.value = listOf(hosts.first().copy(owner = laptop.copy(gen = 4)))
    runCurrent()
    store.retryFailed()
    runCurrent()
    assertTrue(store.state.value.failures.isEmpty())
    assertEquals(2, calls.count { it.second == "projects.mutate" })
  }

  @Test fun deviceSignInAndDisconnectKeepOtherHosts() = runTest {
    val store = store(AdminPage.SourceControl)
    fun forge() = store.state.value.hosts.first().integrations.first()
    assertEquals(listOf("pat"), forge().accounts)
    assertFalse(store.state.value.hosts.first().integrations.last().canSignIn)
    store.signIn(laptop, github)
    runCurrent()
    assertEquals("ABC-123", store.state.value.hosts.first().prompt?.code)
    assertEquals("github.com", calls.last().third.fields().text("host"))
    signIn.complete(Unit)
    runCurrent()
    assertTrue(forge().signedIn)
    store.disconnect(laptop, github)
    runCurrent()
    assertFalse(forge().signedIn)
    val sessions = settings.fields().child("sourceControlHosts").child("github").child("signIns")
    assertEquals("redacted", sessions.text("company"))
    assertEquals("", sessions.text("github.com"))
    assertTrue(calls.none { it.second.startsWith("orchestration.") })
  }

  @Test fun leavingCancelsSignInAndStopsDemand() = runTest {
    val store = ProjectAdminStore(backgroundScope, client, StandardTestDispatcher(testScheduler))
    val previous = store.open(AdminPage.Projects)
    val token = store.open(AdminPage.SourceControl)
    store.exit(previous)
    runCurrent()
    store.signIn(laptop, github)
    runCurrent()
    store.exit(token)
    runCurrent()
    assertEquals("sourceControl.signInCancel", calls.last().second)
    val count = calls.size
    machineList.value = emptyList()
    signIn.complete(Unit)
    store.refresh(laptop)
    runCurrent()
    assertEquals(count, calls.size)
    assertTrue(store.state.value.hosts.isEmpty())
  }

  @Test fun defaultsWriteSparseChangesAndPreserveUnrelatedProjectOverrides() = runTest {
    val store = store()
    fun host() = store.state.value.hosts.first()
    val before = host().defaults!!
    val selected = before.copy(
      model = ModelSelection("codex", "one"), fallback = ModelSelection("other", "two"),
      workspace = WorkspaceMode.Worktree, permission = PermissionMode.Ask,
      inactiveDays = null, settleMerged = false, keepPullRequests = true,
    )
    store.save(laptop, null, before, selected)
    runCurrent()
    assertEquals(selected, host().defaults)
    val projectBefore = host().defaultsFor(id)!!
    assertEquals(PermissionMode.Auto, projectBefore.permission)
    val overrides = projectBefore.copy(model = null, inactiveDays = 90, permission = PermissionMode.Edits)
    store.save(laptop, id, projectBefore, overrides)
    runCurrent()
    assertEquals(overrides, host().defaultsFor(id))
    val entry = settings.fields().child("projectSettingsOverrides").child("garden")
    assertEquals("42", entry["future"])
    assertEquals("null", entry["defaultModelSelection"])
    assertFalse("fallbackModelSelection" in entry)
    assertFailsWith<IllegalArgumentException> { before.copy(inactiveDays = 91) }
    assertFailsWith<IllegalArgumentException> { settings.fields().defaultsPatch(id, overrides, overrides.copy(fallback = null)) }
    store.save(laptop, id, overrides, null)
    runCurrent()
    assertEquals(selected, host().defaultsFor(id))
    assertEquals(mapOf("future" to "42"), settings.fields().child("projectSettingsOverrides").child("garden"))
  }
}
