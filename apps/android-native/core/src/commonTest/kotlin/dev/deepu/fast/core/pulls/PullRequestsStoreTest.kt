package dev.deepu.fast.core.pulls

import dev.deepu.fast.core.EnvironmentId
import dev.deepu.fast.core.Owner
import dev.deepu.fast.core.ProjectId
import kotlin.test.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.*

@OptIn(ExperimentalCoroutinesApi::class)
class PullRequestsStoreTest {
  private val laptop = PullsHost(Owner(mac, 1), true)
  private val desktop = PullsHost(Owner(msi, 1), true)

  private class Client(vararg initial: PullsHost) : PullsClient {
    override val hosts = MutableStateFlow(initial.toList())
    val calls = mutableListOf<Pair<EnvironmentId, String>>()
    var list: suspend (EnvironmentId, String) -> String = { _, _ -> listJson }
    var detail = detailJson
    var checks = """{"state":"open","checks":[{"name":"test","status":"success"}]}"""
    var current = true
    var activity: suspend () -> String = { """{"comments":[],"commentCount":0,"commentsTruncated":false,"reviewThreads":[],"commits":[]}""" }
    override fun current(owner: Owner) = current && hosts.value.any { it.owner == owner }
    override fun projects(owner: Owner) = emptyMap<ProjectId, String>()
    override suspend fun request(owner: Owner, tag: String, payload: String): String {
      calls += owner.env to tag
      return when (tag) {
        "pullRequests.list" -> list(owner.env, payload)
        "pullRequests.invalidate" -> "null"
        "pullRequests.detail" -> detail
        "pullRequests.activity" -> activity()
        "pullRequests.checks" -> checks
        "pullRequests.linkedThreads" -> """{"threads":[{"id":"t","projectId":"p","title":"Review"}]}"""
        else -> error("unexpected RPC")
      }
    }
  }

  private fun TestScope.store(client: Client, diff: PullRequestDiffTransport? = null) =
    PullRequestsStore(backgroundScope, client, diff, StandardTestDispatcher(testScheduler))

  @Test fun noStartupTrafficAndRefreshOnlyContactsOnlineHosts() = runTest {
    val client = Client(laptop, desktop)
    val store = store(client)
    runCurrent()
    store.refresh()
    store.select(target)
    runCurrent()
    assertTrue(client.calls.isEmpty())
    store.open()
    store.open()
    runCurrent()
    assertEquals(2, client.calls.size)
    assertEquals(1, store.state.value.rows().size)
    client.hosts.value = listOf(laptop.copy(online = false), desktop)
    runCurrent()
    assertEquals(msi, store.state.value.rows().single().entry.ref.environment)
    store.refresh()
    runCurrent()
    assertEquals(listOf(msi to "pullRequests.invalidate", msi to "pullRequests.list"), client.calls.drop(2))
    client.hosts.value = listOf(laptop.copy(online = false))
    runCurrent()
    val saved = store.state.value.rows().single()
    assertEquals(mac, saved.entry.ref.environment)
    assertTrue(saved.stale)
    assertFalse(saved.online)
    store.exit()
    client.hosts.value = listOf(laptop)
    runCurrent()
    assertEquals(4, client.calls.size)
    assertTrue(store.state.value.rows().single().stale)
    client.hosts.value = emptyList()
    runCurrent()
    assertTrue(store.state.value.sources.isEmpty())
  }

  @Test fun preservesPartialResultsAndKeepsOtherMachinesIndependent() = runTest {
    val client = Client(laptop, desktop)
    val store = store(client)
    store.open()
    runCurrent()
    client.list = { env, _ ->
      if (env == mac) page(errors = """{"projectId":"p","message":"unavailable"}""")
      else listJson.replace("quotes", "new")
    }
    store.refresh()
    runCurrent()
    assertEquals("Fix \"new\"", store.state.value.rows().single().entry.title)
    val saved = store.state.value.rows(PullRequestFilter(computer = mac)).single()
    assertTrue(saved.stale)
    assertEquals("pat", saved.entry.viewer)
    client.list = { env, _ -> if (env == mac) "{}" else page() }
    store.refresh()
    runCurrent()
    assertEquals(PullRequestProblem.Malformed, store.state.value.problems[mac])
    assertEquals(mac, store.state.value.rows().single().entry.ref.environment)
    assertTrue(store.state.value.loading.isEmpty())
  }

  @Test fun leavingAndForgettingCancelReadsAndDoNotRepublishCachedPrivateData() = runTest {
    val client = Client(laptop)
    val store = store(client)
    var cancelled = 0
    client.list = { _, _ -> try { awaitCancellation() } finally { cancelled++ } }
    store.open()
    runCurrent()
    assertEquals(setOf(mac), store.state.value.loading)
    store.exit()
    runCurrent()
    assertEquals(1, cancelled)
    client.list = { _, _ -> listJson }
    store.open()
    runCurrent()
    client.activity = { try { awaitCancellation() } finally { cancelled++ } }
    store.select(target)
    runCurrent()
    assertNotNull(store.state.value.selected?.detail)
    client.hosts.value = listOf(PullsHost(Owner(mac, 2), false))
    runCurrent()
    assertEquals(2, cancelled)
    assertEquals(PullRequestsState(), store.state.value)
    store.close()
    store.open()
    runCurrent()
    assertEquals(PullRequestsState(), store.state.value)
  }

  @Test fun independentDetailSectionsAndDemandOnlyChecksAndFiles() = runTest {
    var files = 0
    val client = Client(laptop)
    client.activity = { "[]" }
    val store = store(client) { request ->
      files++
      assertEquals(target, request.ref)
      """{"patch":"","truncated":false,"nextCursor":null}"""
    }
    store.open()
    runCurrent()
    assertNull(store.state.value.selected)
    store.select(target)
    runCurrent()
    val selected = assertNotNull(store.state.value.selected)
    assertEquals(PullRequestProblem.Malformed, selected.problems[PullRequestSection.Activity])
    assertEquals(ChecksState.Failing, selected.detail?.checks?.summary?.state)
    assertEquals(mac, selected.linkedThreads.single().environmentId)
    assertEquals(0, files)
    store.refreshChecks()
    store.files()
    runCurrent()
    assertEquals(1, files)
    val refreshed = assertNotNull(store.state.value.selected)
    assertEquals(ChecksState.Passing, refreshed.detail?.checks?.summary?.state)
    assertEquals(PullRequestState.Draft, refreshed.detail?.entry?.state)
    assertTrue(refreshed.loading.isEmpty())
    assertNotNull(refreshed.diff)
    store.dismiss()
    assertNull(store.state.value.selected)
  }

  @Test fun waitsForFirstConnectionAndExpandsOlderTruncatedListsWithoutCursors() = runTest {
    val client = Client(laptop.copy(online = false))
    val store = store(client)
    val requests = mutableListOf<String>()
    client.list = { _, input ->
      requests += input
      listJson.replace("false", "true")
    }
    store.open()
    runCurrent()
    assertTrue(requests.isEmpty())
    client.hosts.value = listOf(laptop)
    runCurrent()
    store.more(mac)
    runCurrent()
    assertEquals(listOf("""{"state":"all","limit":30}""", """{"state":"all","limit":60}"""), requests)
    assertEquals(1, store.state.value.rows().size)
    client.list = { _, _ -> page(errors = """{"projectId":"p","reason":"forbidden","message":"denied"}""") }
    store.refresh()
    runCurrent()
    assertTrue(store.state.value.rows().isEmpty())
  }

  @Test fun projectDenialCancelsPrivateReadsOnRefreshAndContinuation() = runTest {
    for (continuation in listOf(false, true)) {
      val client = Client(laptop)
      client.list = { _, _ -> listJson.replace("\"nextCursors\":{}", """"nextCursors":{"repo":"next"}""") }
      var cancelled = false
      client.activity = { try { awaitCancellation() } finally { cancelled = true } }
      val store = store(client)
      store.open()
      runCurrent()
      store.select(target)
      runCurrent()
      val selected = assertNotNull(store.state.value.selected)
      assertEquals("a\nb", selected.detail?.body)
      assertTrue(PullRequestSection.Activity in selected.loading)
      val denied = """{"projectId":"p","reason":"forbidden","message":"denied"}"""
      fun healthyProject(json: String) = json.replace("\"p\"", "\"healthy\"").replace("\"number\":7", "\"number\":8")
      client.list = { _, _ -> healthyProject(listJson).replace("\"errors\":[]", """"errors":[$denied]""") }
      if (continuation) store.more(mac) else store.refresh()
      runCurrent()
      assertNull(store.state.value.selected)
      assertTrue(cancelled)
      val healthy = store.state.value.rows().single().entry.ref
      assertEquals(ProjectId("healthy"), healthy.projectId)
      client.detail = healthyProject(detailJson)
      store.select(healthy)
      runCurrent()
      assertEquals(healthy, store.state.value.selected?.detail?.entry?.ref)
      store.close()
    }
  }

  @Test fun otherComputersOtherProjectsAndTemporaryErrorsLeaveSelectionAlone() = runTest {
    val client = Client(laptop, desktop)
    val store = store(client)
    store.open()
    store.select(target)
    runCurrent()
    val detail = assertNotNull(store.state.value.selected?.detail)
    val denied = """{"projectId":"p","reason":"forbidden","message":"denied"}"""
    for (error in listOf("", denied.replace("\"p\"", "\"other\""), denied.replace("forbidden", "unavailable"))) {
      client.list = { env, _ -> page(errors = if (env == msi) denied else error) }
      store.refresh()
      runCurrent()
      assertEquals(detail, store.state.value.selected?.detail)
    }
  }

  @Test fun emptyFinalRetryClearsOnlyContinuationErrors() = runTest {
    val client = Client(laptop)
    client.list = { _, _ -> page(1..1, "next", """{"projectId":"other","message":"offline"}""") }
    val store = store(client)
    store.open()
    runCurrent()
    client.list = { _, _ -> page(cursor = "next", errors = """{"projectId":"p","message":"offline"}""") }
    store.more(mac)
    runCurrent()
    assertTrue(store.state.value.rows().single().stale)
    client.list = { _, _ -> page() }
    store.more(mac)
    runCurrent()
    assertFalse(store.state.value.rows().single().stale)
    assertEquals(ProjectId("other"), store.state.value.sources.single().page.errors.single().projectId)
  }

  @Test fun firstPageFileCapabilitySurvivesContinuationOnlyForThatSelection() = runTest {
    val store = store(Client(laptop)) {
      if (it.cursor == null) """{"patch":"","nextCursor":"next","withheldFilesReadable":true}"""
      else """{"patch":"","omittedFileStats":[{"path":"large"}]}"""
    }
    store.open()
    store.select(target)
    store.files()
    runCurrent()
    store.files(cursor = "next")
    runCurrent()
    val diff = assertNotNull(store.state.value.selected?.diff)
    assertTrue(diff.withheldFilesReadable)
    assertEquals(setOf("large"), diff.withheldPaths)
    store.select(target)
    store.files(cursor = "next")
    runCurrent()
    assertFalse(assertNotNull(store.state.value.selected?.diff).withheldFilesReadable)
  }

  @Test fun omittedWorkflowApprovalCountIsNotAnExplicitZero() {
    val detail = PullRequestCodec.detail(target, detailJson.replaceFirst("{", """{"workflowApprovalsRequired":2,"""))
    val update = PullRequestChecks(PullRequestState.Open, emptyList())
    assertEquals(2, detail.withChecks(update).checks.summary.actionRequired)
    assertEquals(0, detail.withChecks(update.copy(workflowApprovalsRequired = 0)).checks.summary.actionRequired)
  }

  @Test fun explicitPaginationAppendsOnlyDistinctRowsAndDoesNotLoopOnRepeatedCursors() = runTest {
    val client = Client(laptop)
    val store = store(client)
    val page = listJson.replace("\"nextCursors\":{}", """"nextCursors":{"repo":"next"}""")
    client.list = { _, input ->
      if ("\"cursors\":{\"repo\":\"next\"}" in input) page.replace("\"number\":7", "\"number\":8") else page
    }
    store.open()
    runCurrent()
    store.more(mac)
    store.more(mac)
    runCurrent()
    store.more(mac)
    runCurrent()
    assertEquals(2, client.calls.size)
    assertEquals(listOf(7, 8), store.state.value.rows().map { it.entry.key.number })
  }

  private fun page(numbers: IntProgression = IntRange.EMPTY, cursor: String? = null, errors: String = "", configured: Boolean = true): String {
    val rows = numbers.joinToString { n ->
      val date = if (n <= 480) "2026-12-31" else "2026-12-30"
      val repo = "org/repo-${(n - 1) / 30}"
      """{"number":$n,"title":"PR $n","repository":"$repo","projectId":"p","host":"github.com","state":"open",
         "headBranch":"feature","baseBranch":"main","url":"https://github.com/$repo/pull/$n","updatedAt":"${date}T00:00:00Z"}"""
    }
    val cursors = if (cursor == null) "{}" else """{"repo":"$cursor"}"""
    return """{"entries":[$rows],"viewers":{},"truncated":${cursor != null},"nextCursors":$cursors,
      "providers":[{"host":"github.com","configured":$configured,"projectIds":["p"]}],"errors":[$errors]}"""
  }

  @Test fun multiRepositoryRepliesRetainTheNewestDistinctRowsWithinBudget() {
    for (size in listOf(510, 1020)) {
      val result = PullRequestCodec.list(mac, page(size downTo 1))
      assertEquals(500, result.entries.size)
      assertTrue(result.truncated)
      assertFalse(result.hasMore)
      assertEquals(480, result.entries.count { it.key.number <= 480 })
    }
  }

  @Test fun continuationCannotEvictTheNewerHead() = runTest {
    val client = Client(laptop)
    client.list = { _, input -> if ("cursors" in input) page(481..510) else page(1..480, "next") }
    val store = store(client)
    store.open()
    runCurrent()
    store.more(mac)
    runCurrent()
    val result = store.state.value.sources.single().page
    assertEquals(500, result.entries.size)
    assertTrue(result.truncated)
    assertEquals(480, result.entries.count { it.key.number <= 480 })
  }

  @Test fun pagingRetriesTheFailedCursorAndReplacesRecoveredProjectMetadata() = runTest {
    val client = Client(laptop)
    val requests = mutableListOf<String>()
    client.list = { _, input ->
      requests += input
      when (requests.size) {
        1 -> page(1..1, "next")
        2 -> page(cursor = "next", errors = """{"projectId":"p","message":"offline"}""", configured = false)
        else -> page(2..2)
      }
    }
    val store = store(client)
    store.open()
    runCurrent()
    store.more(mac)
    runCurrent()
    val failed = store.state.value.sources.single().page
    assertFalse(failed.providers.single().configured)
    assertEquals("next", failed.nextCursors["repo"])
    store.more(mac)
    runCurrent()
    assertEquals(requests[1], requests[2])
    val recovered = store.state.value.sources.single().page
    assertTrue(recovered.errors.isEmpty())
    assertTrue(recovered.providers.single().configured)
    assertTrue(store.state.value.rows().none { it.stale })
  }

  @Test fun loadingMoreAfterReconnectCannotCertifyCachedRows() = runTest {
    val client = Client(laptop)
    client.list = { _, input -> if ("cursors" in input) page(2..2) else page(1..1, "next") }
    val store = store(client)
    store.open()
    runCurrent()
    client.hosts.value = listOf(laptop.copy(online = false))
    runCurrent()
    client.hosts.value = listOf(laptop)
    runCurrent()
    store.more(mac)
    runCurrent()
    assertTrue(store.state.value.rows().first { it.entry.key.number == 1 }.stale)
  }

  @Test fun onlyCompleteEmptyListsCanClearAPreviousPage() = runTest {
    val client = Client(laptop)
    val store = store(client)
    store.open()
    runCurrent()
    client.list = { _, _ -> """{"entries":[]}""" }
    store.refresh()
    runCurrent()
    assertEquals(PullRequestProblem.Malformed, store.state.value.problems[mac])
    assertTrue(store.state.value.rows().single().stale)
    client.list = { _, _ -> page() }
    store.refresh()
    runCurrent()
    assertTrue(store.state.value.rows().isEmpty())
    assertTrue(store.state.value.problems.isEmpty())
  }

  @Test fun obsoleteFailuresDoNotResurrectForgottenComputers() = runTest {
    val client = Client(laptop)
    val store = store(client)
    store.open()
    runCurrent()
    client.list = { _, _ ->
      client.current = false
      error("revoked")
    }
    store.refresh()
    runCurrent()
    assertEquals(PullRequestsState(), store.state.value)
  }

  @Test fun checksRespectObservationOrderAndCannotReopenTerminalStates() = runTest {
    val client = Client(laptop)
    val store = store(client)
    store.open()
    for (state in listOf("merged", "closed")) {
      client.detail = detailJson.replace("\"open\"", "\"$state\"").replaceFirst("{", """{"observedAt":200,""")
      store.select(target)
      runCurrent()
      val initial = assertNotNull(store.state.value.selected?.detail)
      fun refresh(at: Int) {
        client.checks = """{"state":"open","observedAt":$at,"checks":[{"name":"job $at","status":"success"}]}"""
        store.refreshChecks()
        runCurrent()
      }
      refresh(100)
      assertEquals(initial, store.state.value.selected?.detail)
      refresh(300)
      refresh(250)
      val updated = assertNotNull(store.state.value.selected?.detail)
      assertEquals(initial.entry.state, updated.entry.state)
      assertEquals("job 300", updated.checks.checks.single().name)
      client.checks = "null"
      store.refreshChecks()
      runCurrent()
      assertEquals(updated, store.state.value.selected?.detail)
    }
  }
}
