package dev.deepu.fast.core.projects

import dev.deepu.fast.core.EnvironmentId
import dev.deepu.fast.core.Owner
import dev.deepu.fast.core.ProjectId
import dev.deepu.fast.core.pulls.MAX_REPLY
import dev.deepu.fast.core.wire.WireFault
import kotlin.test.*
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.withContext
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.*

@OptIn(ExperimentalCoroutinesApi::class)
class AddProjectTest {
  private val owner = Owner(EnvironmentId("host"), 1)
  private val computer = AdminMachine(owner, "Host", true, true, false, sourceWrite = true, filesRead = true)
  private val hosts = MutableStateFlow(listOf(computer))
  private val writes = mutableListOf<Pair<String, Fields>>()
  private var fail = false
  private var phase = "done"
  private val client = object : ProjectAdminClient {
    override val machines = hosts
    override fun clones(owner: Owner) = flowOf("""[{"projectId":"existing","phase":"running"}]""",
      """[{"projectId":"other","phase":"done"},{"projectId":"existing","phase":"$phase"}]""")
    override suspend fun request(owner: Owner, method: String, payload: String): String {
      assertEquals(this@AddProjectTest.owner, owner)
      val input = payload.fields()
      when (method) {
        "orchestration.getArchivedShellSnapshot" -> return """{"snapshotSequence":1,"projects":[]}"""
        "server.getSettings" -> return "{}"
        "filesystem.browse" -> {
          assertEquals("~/", input.required("partialPath"))
          return """{"parentPath":"/home","entries":[{"name":"work","fullPath":"/home/work"}]}"""
        }
      }
      writes.add(method to input)
      if (fail) throw AdminFailure("Access denied")
      return when (method) {
        "projects.mutate" -> (input + ("id" to input.getValue("projectId"))).json()
        "projects.createNew" -> """{"projectId":"new","workspaceRoot":"/work/new","commitError":"failed"}"""
        "projectClone.start" -> """{"projectId":"existing","cwd":"/work/tea","remoteUrl":"https://gitea.com/gitea/tea","repository":null}"""
        else -> error(method)
      }
    }
  }

  private fun TestScope.open(): ProjectAdminStore {
    val store = ProjectAdminStore(backgroundScope, client, StandardTestDispatcher(testScheduler))
    store.open(AdminPage.Projects)
    runCurrent()
    return store
  }

  @Test fun browseAndRegisterAnEmptyHostsFirstFolder() = runTest {
    val store = open()
    val folder = store.browse(owner, "").folders.single()
    store.add(owner, AddProject.Folder(folder.path))
    runCurrent()
    val (method, input) = writes.single()
    assertEquals("projects.mutate", method)
    assertEquals("project.create", input.required("type"))
    assertNotEquals(input.required("commandId"), input.required("projectId"))
    assertEquals("true", input["createWorkspaceRootIfMissing"])
    assertEquals("work", store.state.value.projects.single().title)
    assertEquals(folder.path, store.state.value.projects.single().workspacePath)
  }

  @Test fun pathsRespectTheConnectedComputersRoots() {
    val posix = computer.copy(homeDirectory = "/Users/sam")
    val windows = computer.copy(scratch = "C:\\Users\\sam\\scratch")
    for (path in listOf("C:\\work", "D:/work", "\\\\server\\share")) {
      assertNotNull(AddProject.Folder(path).problem(posix))
      assertNotNull(AddProject.Clone("org/repo", path).problem(posix))
      assertNull(AddProject.Folder(path).problem(windows))
      assertNull(AddProject.Clone("org/repo", path).problem(windows))
      assertNotNull(AddProject.Folder(path).problem(computer))
      assertNotNull(AddProject.Clone("org/repo", path).problem(computer))
      assertFalse(validHostPath(path))
      assertFalse(validHostPath(path, computer.copy(homeDirectory = "unknown")))
    }
    assertNotNull(AddProject.Folder("/home/sam/work").problem(windows))
    assertNotNull(AddProject.Clone("org/repo", "/work").problem(windows))
    assertNull(AddProject.Folder("/work").problem(posix))
    assertNull(AddProject.Folder("~/work").problem(windows))
  }

  @Test fun browseLimitsEntriesAndUtf8BytesBeforeMaterializingRows() {
    val row = """{"name":"work","fullPath":"/home/work"}"""
    fun listing(count: Int) = """{"parentPath":"/home","entries":[${List(count) { row }.joinToString()}]}"""
    assertEquals(1000, readFolders(listing(1000)).folders.size)
    assertFailsWith<WireFault> { readFolders(listing(1001)) }
    val tooLarge = "界".repeat(MAX_REPLY / 3 + 1)
    assertFailsWith<WireFault> { readFolders("""{"parentPath":"/$tooLarge","entries":[]}""") }
  }

  @Test fun cancelledAddIgnoresAResponseThatArrivesAfterDismissal() = runTest {
    val release = CompletableDeferred<Unit>()
    val delayed = object : ProjectAdminClient by client {
      override suspend fun request(owner: Owner, method: String, payload: String): String {
        if (method == "projects.createNew") withContext(NonCancellable) { release.await() }
        return client.request(owner, method, payload)
      }
    }
    val store = ProjectAdminStore(backgroundScope, delayed, StandardTestDispatcher(testScheduler))
    store.open(AdminPage.Projects)
    runCurrent()
    val request = store.add(owner, AddProject.New("Late")) { fail("Dismissed sheet received the callback") }
    runCurrent()
    assertTrue(store.state.value.hosts.single().busy)
    assertNotNull(request).cancel()
    release.complete(Unit)
    runCurrent()
    assertFalse(store.state.value.hosts.single().busy)
    assertTrue(store.state.value.projects.isEmpty())
    store.add(owner, AddProject.New("Next"))
    runCurrent()
    assertEquals("Next", store.state.value.projects.single().title)
  }

  @Test fun startingAnotherCloneReleasesThePreviousSubscription() = runTest {
    var started = 0
    var cancelled = 0
    val observing = object : ProjectAdminClient by client {
      override fun clones(owner: Owner) = flow<String> {
        started++
        try { awaitCancellation() } finally { cancelled++ }
      }
    }
    val store = ProjectAdminStore(backgroundScope, observing, StandardTestDispatcher(testScheduler))
    val visit = store.open(AdminPage.Projects)
    runCurrent()
    repeat(2) {
      store.add(owner, AddProject.Clone("org/repo", "/work/repo"))
      runCurrent()
    }
    assertEquals(2, started)
    assertEquals(1, cancelled)
    store.exit(visit)
    runCurrent()
    assertEquals(2, cancelled)
  }

  @Test fun rejectionKeepsTheListEmptyAndCreatedWithCommitErrorIsStillAdded() = runTest {
    val store = open()
    fail = true
    store.add(owner, AddProject.New("New"))
    runCurrent()
    assertTrue(store.state.value.projects.isEmpty())
    assertEquals("Access denied", store.state.value.hosts.single().error)
    fail = false
    store.add(owner, AddProject.New(" New "))
    runCurrent()
    assertEquals("New", writes.last().second.required("name"))
    assertEquals(ProjectId("new"), store.state.value.projects.single().ref.projectId)
    assertNotNull(store.state.value.hosts.single().notice)
  }

  @Test fun cloneIsRegisteredOnceAndLateFailureUsesTheReturnedProjectId() = runTest {
    phase = "failed"
    val store = open()
    val input = AddProject.Clone("https://gitea.com/gitea/tea/milestone/42", "/work/tea")
    store.add(owner, input)
    store.add(owner, input)
    runCurrent()
    val (method, fields) = writes.single()
    assertEquals("projectClone.start", method)
    assertEquals("https://gitea.com/gitea/tea", fields.required("remoteUrl"))
    assertEquals("/work/tea", fields.required("destinationPath"))
    assertEquals("tea", fields.required("title"))
    assertTrue(fields.required("createdAt").endsWith("Z"))
    assertEquals("existing", store.state.value.projects.single().ref.projectId.value)
    assertTrue(store.state.value.hosts.single().notice.orEmpty().contains("failed"))
    assertFalse(store.state.value.hosts.single().busy)
  }

  @Test fun permissionChangesAndInvalidPathsCannotSendWrites() = runTest {
    val store = open()
    for (input in listOf(AddProject.New(" "), AddProject.New("../bad"), AddProject.Folder("relative"),
      AddProject.Clone("file:///tmp/other", "/work"), AddProject.Clone("org/repo", "/work/../bad"))) {
      store.add(owner, input)
      runCurrent()
    }
    hosts.value = listOf(computer.copy(operate = false, sourceWrite = false, filesRead = false))
    runCurrent()
    assertFailsWith<AdminFailure> { store.browse(owner, "~/") }
    for (input in listOf(AddProject.New("Example"), AddProject.Folder("/work"), AddProject.Clone("org/repo", "/work"))) {
      store.add(owner, input)
      runCurrent()
      assertNotNull(store.state.value.hosts.single().error)
    }
    assertTrue(writes.isEmpty())
  }

  @Test fun forgePagesAndShorthandNormalizeWithoutTruncatingMountedRepositories() {
    val urls = mapOf(
      "https://github.com/team/app/pull/42/files?x=3#diff" to "https://github.com/team/app",
      "https://codeberg.org/owner/wiki/milestones/1" to "https://codeberg.org/owner/wiki",
      "https://gitea.com/gitea/tea/milestone/42" to "https://gitea.com/gitea/tea",
      "https://forgejo.example/git/org/repo/src/branch/main/file" to "https://forgejo.example/git/org/repo",
      "https://forgejo.example/git/org/wiki" to "https://forgejo.example/git/org/wiki",
      "git clone git@github.com:org/repo.git" to "git@github.com:org/repo.git",
      "gh repo clone org/repo" to "https://github.com/org/repo.git",
    )
    urls.forEach { (input, expected) -> assertEquals(expected, normalizeCloneUrl(input)) }
    for (invalid in listOf("", "https://", "git clone --bare org/repo", "git clone https://github.com/team/app;pwd",
      "https://gitea.com/user/settings", "https://codeberg.org/explore/repos", "file:///repo", "https://token@github.com/team/app", "https://github.com/org/../app")) {
      assertNull(normalizeCloneUrl(invalid))
    }
    assertEquals("D:\\Code\\repo", cloneDestination("D:\\Code", "git@github.com:team/repo.git"))
    assertEquals("/work/repo", cloneDestination("/work/repo", "https://github.com/team/repo"))
  }
}
