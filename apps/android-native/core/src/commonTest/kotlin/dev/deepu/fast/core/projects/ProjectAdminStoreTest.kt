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
  private val hosts = listOf(laptop, desktop).map { AdminMachine(it, it.env.value, true, true, true) }
  private val calls = mutableListOf<Triple<Owner, String, String>>()
  private var failed: Owner? = null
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

  @Test fun archivePreservesHistoryAndRemovalIsBoundToConfirmedSnapshot() = runTest {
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
    assertEquals("89", deletion["snapshotSequence"])
    assertEquals("[]", deletion["expectedThreadIds"])
    change(ProjectChange.Remove)
    assertTrue(store.state.value.groups.isEmpty())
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
    val store = store(AdminPage.SourceControl)
    store.signIn(laptop, github)
    runCurrent()
    store.exit()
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
