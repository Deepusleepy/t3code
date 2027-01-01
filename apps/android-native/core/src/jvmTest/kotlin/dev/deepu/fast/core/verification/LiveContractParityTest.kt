package dev.deepu.fast.core.verification

import androidx.sqlite.driver.bundled.BundledSQLiteDriver
import dev.deepu.fast.core.*
import dev.deepu.fast.core.domain.*
import dev.deepu.fast.core.facts.*
import dev.deepu.fast.core.issues.*
import dev.deepu.fast.core.newthread.ModelPick
import dev.deepu.fast.core.persist.*
import dev.deepu.fast.core.picker.provider
import dev.deepu.fast.core.picker.providersIn
import dev.deepu.fast.core.present.*
import dev.deepu.fast.core.pulls.PullRequestCodec
import dev.deepu.fast.core.reduce.ShellReducer
import dev.deepu.fast.core.reduce.ShellReduction
import dev.deepu.fast.core.testing.shellValues
import dev.deepu.fast.core.wire.WireFault
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runTest
import kotlin.test.*

private val desk = EnvironmentId("desk")
private val project = ProjectId("p")
private val issue = IssueRef(desk, project, IssueScope("github", "example.org", "org/repo"), "7")
private const val actor = """{"login":"sam","name":null,"avatarUrl":null}"""
private const val dates = """"createdAt":"2026-12-08T00:00:00Z","updatedAt":"2026-12-09T00:00:00Z""""
private const val pull = """{"provider":"github","host":"example.org","projectId":"p","projectTitle":"Repo",
  "repository":"org/repo","number":7,"title":"Fix search","url":"https://example.org/org/repo/pull/7",
  "author":$actor,"headBranch":"work","baseBranch":"main","state":"open","isDraft":false,
  "mergeability":"unknown","additions":0,"deletions":0,$dates,"viewerReviewRequested":false,"labels":[]}"""

private fun pulls(entry: String = "", ids: String = "") = """{"entries":[$entry],"errors":[],
  "providers":[{"host":"example.org","kind":"github","searchesOnHost":true,"projectCount":1,"detail":null,"configured":true$ids}],"truncated":false,"viewers":{},"nextCursors":{}}"""

private const val summary = """"tracker":"github","host":"example.org","scope":"org/repo","key":"7","displayKey":"#7",
  "projectId":"p","projectTitle":"Repo","title":"Search","url":"https://example.org/org/repo/issues/7",
  "author":$actor,"state":{"category":"open","name":"Open"},$dates,"closedAt":null,"assignees":[],"labels":[],"commentCount":1"""
private const val scopeRef = """{"projectId":"p","tracker":"github","scope":"org/repo"}"""
private const val event = """{"id":"e","kind":"reopened","actor":null,"detail":null,"createdAt":"2026-12-09T00:00:00Z"}"""
private const val list = """{"entries":[{$summary}],"viewers":{},"nextCursors":{},"trackers":[],"errors":[]}"""
private const val detail = """{$summary,"body":"Details","writable":true,"viewer":null,"states":[],
  "capabilities":{"create":true,"edit":true,"comment":true,"labels":true,"assignees":true,"reactions":true,
    "templates":true,"linkedPullRequests":true,"events":true,"search":true},
  "viewerPermissions":{"setState":true,"comment":true,"edit":true,"labels":true,"assignees":true},
  "comments":[{"id":"c","body":"Hi","author":null,"createdAt":"2026-12-09T00:00:00Z","url":null}],
  "commentsCursor":null,"events":[$event],"linkedPullRequests":[]}"""

private fun String.withNull(key: String) = dropLast(1) + ""","$key":null}"""

private fun catalog(): HostFacts {
  val model = ModelFacts("one", "One", null, null, true, false, false)
  val providers = listOf("codex", "claude-1", "claude-2", "cursor", "grok").map {
    ProviderFacts(it, it.substringBefore('-'), it, it == "codex", true, null, emptyList(), true, listOf(model))
  }
  return HostFacts(desk, "Desk", "1", providers, LaunchDefaults(null, null, null, null),
    mapOf(project to ProjectDefaults(false, null, null, null, null, null, mapOf("codex" to false, "cursor" to true))),
    null, null, emptyList(), emptyList(), HostAbilities(false, false, false, false, false, false), null, null, true)
}

private val now = 1_798_761_600_000L
private fun inbox(delegated: Boolean): ThreadListModel {
  val seed = shellValues("shell/two-projects-same-titles").fold(null as ShellState?) { state, value ->
    (ShellReducer.reduce(state, value) as? ShellReduction.Applied)?.state ?: state
  }!!.threads["t3"]!!
  val state = (1..if (delegated) 5 else 1).fold(ShellState.Empty) { shell, index ->
    val id = ThreadId("wave-$index")
    val run = RunId("run-$index")
    val at = Timestamp(now - 24 * 86_400_000L + index)
    val thread = seed.copy(id = id, title = "Wave $index", lineage = Lineage(null, id, LineageKind.Listed),
      delegatedFrom = if (delegated) ThreadReference(ThreadId("parent"), EnvironmentId("remote"), "Parent") else null,
      latestRunId = run, activeRunId = if (delegated) null else run, activityLive = !delegated,
      status = if (delegated) RunStatus.Completed else RunStatus.Running,
      latestRunCompletedAt = if (delegated) at else Timestamp.None, lastVisitedAt = Timestamp(now),
      settledAt = Timestamp.None, settledOverride = null, archivedAt = Timestamp.None, deletedAt = Timestamp.None,
      pendingRequest = PendingRequest(RuntimeRequestId("ask-$index"), RequestKind.UserInput, at, blocking = false))
    shell.copy(threads = shell.threads.put(id.value, thread))
  }
  val host = HostThreads(ThreadListPresenter(desk, "Desk"), state, emptySet(), emptyList(), live = true)
  return Inbox.empty().next(listOf(host), now).model
}

class LiveContractParityTest {
  @Test fun omittedAndPopulatedProjectsAndRequiredFields() {
    assertEquals(emptySet(), PullRequestCodec.list(desk, pulls()).providers.single().projectIds)
    val page = PullRequestCodec.list(desk, pulls(pull, ""","projectIds":["p"]"""))
    assertEquals(setOf(project), page.providers.single().projectIds)
    assertEquals("sam", page.entries.single().author?.login)
    assertEquals(issue, IssueCodec.list(desk, list).entries.single().ref)
    assertEquals(issue, IssueCodec.detail(issue, detail).entry.ref)
    assertFailsWith<WireFault> { PullRequestCodec.list(desk, pulls(pull.replace("\"number\":7", "\"number\":null"))) }
    assertFailsWith<WireFault> { IssueCodec.list(desk, list.replace("\"key\":\"7\"", "\"key\":null")) }
  }

  @Test fun disabledThreadStillResolvesAndLiveTopLevelQuestionsRemain() {
    val existing = catalog().providers.provider(ModelPick("claude-2", "one"))
    assertEquals(false, existing?.enabled)
    assertEquals("One", existing?.modelFor("one")?.label)
    assertEquals("wave-1", inbox(false).waiting.single().ref.threadId.value)
  }
}

class Beta4AcceptanceTest {
  @Test fun pullRequestsListNullProjectIds() {
    val page = PullRequestCodec.list(desk, pulls(ids = ""","projectIds":null"""))
    assertEquals(emptySet(), page.providers.single().projectIds)
  }

  @Test fun pullActorNullIsBot() = checkPull(pull.replace(actor, actor.withNull("isBot")))
  @Test fun pullNullRebaseRequired() = checkPull(pull.withNull("rebaseRequired"))
  @Test fun pullNullVisibility() = checkPull(pull.withNull("visibility"))
  @Test fun pullNullViewer() = checkPull(pull.withNull("viewer"))

  private fun checkPull(entry: String) {
    assertEquals(PullRequestCodec.list(desk, pulls(pull)).entries, PullRequestCodec.list(desk, pulls(entry)).entries)
  }

  @Test fun issuesListNullCloseReason() = checkList(list.replace("\"Open\"", "\"Open\",\"closeReason\":null"))
  @Test fun issuesListNullActorFlag() = checkList(list.replace(actor, actor.withNull("isBot")))
  @Test fun issuesListNullScopes() = checkList(list.withNull("scopes"))
  @Test fun issuesListNullScopeHost() {
    fun scoped(ref: String) = IssueCodec.list(desk, list.dropLast(1) + ""","scopes":[$ref]}""")
    assertEquals(scoped(scopeRef), scoped(scopeRef.withNull("host")))
  }

  @Test fun issuesDetailNullEventReference() = checkDetail(detail.replace(event, event.withNull("reference")))
  @Test fun issuesDetailNullAudience() = checkDetail(detail.withNull("commentAudiences"))
  @Test fun issuesDetailNullInternal() = checkDetail(detail.replace("\"url\":null", "\"url\":null,\"internal\":null"))
  @Test fun issuesDetailNullCapability() = checkDetail(detail.replace("\"search\":true", "\"search\":true,\"internalComments\":null"))

  private fun checkList(text: String) {
    assertEquals(IssueCodec.list(desk, list), IssueCodec.list(desk, text))
  }

  private fun checkDetail(text: String) {
    assertEquals(IssueCodec.detail(issue, detail), IssueCodec.detail(issue, text))
  }

  @Test fun completedRemoteWavesDoNotAskWhileWorking() {
    val model = inbox(true)
    assertTrue(model.rows.isEmpty())
    assertEquals(0, model.badge)
    assertEquals(emptyList(), model.waiting.map { it.ref.threadId.value })
  }

  @Test fun disabledProvidersAreExcludedAfterProjectOverrides() {
    val facts = catalog()
    assertEquals(listOf(listOf("codex"), listOf("cursor")), listOf(null, project).map { id ->
      facts.providersIn(id).map { it.instanceId }
    })
  }

  @Test fun connectOnlyRestartRetainsStartupOwnerAndCachedThread() = runTest {
    val temp = TempStorage()
    val dispatcher = StandardTestDispatcher(testScheduler)
    val vault = MemoryVault()
    val driver = BundledSQLiteDriver()
    suspend fun open() = Storage.open(driver, temp.paths, JvmDatabaseFiles, vault,
      StorageDispatchers(dispatcher, dispatcher, dispatcher), backgroundScope, { "connect.saved" })
    val first = open()
    val owner = first.pair("desk").owner
    val thread = ThreadId("cached")
    val paint = Blob.adopt(byteArrayOf(7))
    first.cache.submit(CacheChange.ThreadBase(owner, thread, 1, paint, 1, null, paint))
    first.cache.flush()
    assertNotNull(first.cache.paint(owner, thread))
    first.close()
    val reopened = open()
    try {
      val startup = reopened.takeStartup().registrations
      val current = startup.singleOrNull()?.owner ?: reopened.pair("desk").owner
      reopened.cache.flush()
      val cached = reopened.cache.paint(current, thread)
      assertEquals(Triple(listOf(owner), owner, true), Triple(startup.map { it.owner }, current, cached != null))
    } finally {
      reopened.close()
    }
  }
}
