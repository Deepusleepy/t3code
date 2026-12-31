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
    var activity: suspend () -> String = { """{"comments":[],"reviewThreads":[]}""" }
    override fun current(owner: Owner) = hosts.value.any { it.owner == owner }
    override fun projects(owner: Owner) = emptyMap<ProjectId, String>()
    override suspend fun request(owner: Owner, tag: String, payload: String): String {
      calls += owner.env to tag
      return when (tag) {
        "pullRequests.list" -> list(owner.env, payload)
        "pullRequests.invalidate" -> "null"
        "pullRequests.detail" -> detailJson
        "pullRequests.activity" -> activity()
        "pullRequests.checks" -> """{"state":"open","checks":[{"name":"test","status":"success"}]}"""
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
      if (env == mac) """{"entries":[],"errors":[{"projectId":"p","message":"unavailable"}]}"""
      else listJson.replace("quotes", "new")
    }
    store.refresh()
    runCurrent()
    assertEquals("Fix \"new\"", store.state.value.rows().single().entry.title)
    val saved = store.state.value.rows(PullRequestFilter(computer = mac)).single()
    assertTrue(saved.stale)
    assertEquals("pat", saved.entry.viewer)
    client.list = { env, _ -> if (env == mac) "{}" else """{"entries":[]}""" }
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
    client.list = { _, _ -> """{"entries":[],"errors":[{"projectId":"p","reason":"forbidden","message":"denied"}]}""" }
    store.refresh()
    runCurrent()
    assertTrue(store.state.value.rows().isEmpty())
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
}
