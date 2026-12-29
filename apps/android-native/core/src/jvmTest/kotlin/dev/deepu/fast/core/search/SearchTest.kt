package dev.deepu.fast.core.search

import dev.deepu.fast.core.EnvironmentId
import dev.deepu.fast.core.MessageId
import dev.deepu.fast.core.ProjectId
import dev.deepu.fast.core.domain.*
import dev.deepu.fast.core.engine.SessionIdentity
import dev.deepu.fast.core.fakehost.FakeHost
import dev.deepu.fast.core.fakehost.FakeWorld
import dev.deepu.fast.core.net.HttpTransport
import dev.deepu.fast.core.net.WireSocketFactory
import dev.deepu.fast.core.net.string
import dev.deepu.fast.core.runtime.*
import kotlin.test.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.test.*

@OptIn(ExperimentalCoroutinesApi::class)
class SearchTest {
  @Test
  fun mixedComputersRetainCollidingThreadsWithScopedProjectAndOfflineFallback() = runTest {
    val rig = CoreRig(this)
    val remote = FakeHost(backgroundScope)
    val away = FakeWorld(remote, backgroundScope, environment = "away", origin = "http://away.t3.local")
    fun host(url: String) = if ("away.t3.local" in url) remote else rig.host
    rig.http = HttpTransport { host(it.url).execute(it) }
    rig.sockets = WireSocketFactory { url, headers, listener -> host(url).open(url, headers, listener) }
    rig.start()
    rig.pair()
    assertIs<PairResult.Paired>(rig.core.pair(away.pairingLink))
    rig.pass()
    val core = rig.core
    val hosts = core.environments.value
    val labels = hosts.associate { it.id to it.label }
    val rows = core.threads.value.rows
    val term = SearchTerms("scróll fix")
    val mixed = term.matches(SearchScope(), rows, labels, emptyList()) { core.shell(it)?.value?.state }
    assertEquals(2, mixed.size)
    assertEquals(2, mixed.map { it.ref.environmentId }.distinct().size)
    assertEquals(1, mixed.map { it.ref.threadId }.distinct().size)
    val scope = SearchScope(EnvironmentId("away"), ProjectId("project-site"))
    assertEquals(1, term.matches(scope, rows, labels, emptyList()) { null }.size)
    assertTrue(term.matches(scope.copy(project = ProjectId("project-app")), rows, labels, emptyList()) { null }.isEmpty())
    val offline = hosts.map { if (it.id == scope.computer) it.copy(link = LinkStatus.Offline) else it }
    val result = core.search(" composer ", SearchScope(), offline).first { it.pending == 0 }
    assertEquals(1, result.pages.count { it.result == null })
    assertTrue(remote.requestsFor("orchestration.searchThreads").isEmpty())
    assertEquals("composer", rig.host.requestsFor("orchestration.searchThreads").single().payload.string("query"))
    val body = SearchTerms("composer").matches(SearchScope(), rows, labels, result.pages) { core.shell(it)?.value?.state }
    assertTrue(body.any { it.message != null && it.snippet != null })
    assertEquals(body.size, body.distinctBy { it.ref }.size)
    rig.assertQuiet()
  }

  @Test
  fun aDifferentHostsIncompleteShelfCannotHideALocalTitle() = runTest {
    val rig = CoreRig(this)
    rig.world.elsewhere("thread-2", "thread.settle")
    rig.world.olderBefore = "2026-12-15T00:00:00.000Z"
    val remote = FakeHost(backgroundScope)
    val away = FakeWorld(remote, backgroundScope, environment = "away", origin = "http://away.t3.local")
    away.elsewhere("thread-2", "thread.metadata.update", "title" to "Quartz cached")
    away.elsewhere("thread-2", "thread.settle")
    away.elsewhere("thread-3", "thread.metadata.update", "title" to "Quartz duplicate")
    away.elsewhere("thread-3", "thread.settle")
    rig.world.elsewhere("thread-3", "thread.metadata.update", "title" to "Quartz home")
    fun host(url: String) = if ("away.t3.local" in url) remote else rig.host
    rig.http = HttpTransport { host(it.url).execute(it) }
    rig.sockets = WireSocketFactory { url, headers, listener -> host(url).open(url, headers, listener) }
    rig.start()
    rig.pair()
    val core = rig.core
    assertIs<PairResult.Paired>(core.pair(away.pairingLink))
    rig.pass()
    val awayId = EnvironmentId("away")
    val list = core.threads.value
    assertTrue(list.rows.none { it.title == "Quartz cached" })
    val before = core.shell(awayId)!!.value
    val hosts = core.environments.value.map { if (it.id == awayId) it.copy(link = LinkStatus.Offline) else it }
    suspend fun hits(scope: SearchScope, query: String) = SearchTerms(query).matches(
      scope, list.searchableRows, emptyMap(), core.search(query, scope, hosts).first { it.pending == 0 }.pages,
    ) { core.shell(it)?.value?.state }
    val mixed = hits(SearchScope(), "quartz")
    assertEquals(3, mixed.size)
    assertEquals(2, mixed.count { it.ref.threadId.value == "thread-3" })
    assertEquals(awayId, hits(SearchScope(awayId), "cached").single().ref.environmentId)
    assertSame(before, core.shell(awayId)!!.value)
    assertTrue(core.threads.value.rows.none { it.title == "Quartz cached" })
    assertTrue(remote.requestsFor("orchestration.searchThreads").isEmpty())
    for (computer in listOf(remote, rig.host)) assertTrue(computer.requestsFor("orchestration.getOlderSettledThreads").isEmpty())
    rig.assertQuiet()
  }

  @Test
  fun olderTitleAndBodyHitsStayOutsideTheLiveCursorAndRespectScope() = runTest {
    val rig = CoreRig(this)
    val ref = rig.ref(1)
    rig.world.elsewhere(ref.threadId.value, "thread.settle")
    rig.world.olderBefore = "2026-12-15T00:00:00.000Z"
    rig.start()
    rig.pair()
    rig.pass()
    val core = rig.core
    val shell = checkNotNull(core.shell(ref.environmentId))
    val before = shell.value
    val query = "Fix scroll"
    val page = core.search(query, SearchScope(), core.environments.value).first { it.pending == 0 }.pages.single()
    val older = assertNotNull(page.result).threads.single()
    val hit = SearchMatch(ref.threadId, older.projectId, "user", "fix scroll", null, 4.0, 1L, MessageId("m"))
    val terms = SearchTerms(query)
    suspend fun results(value: SearchPage) = terms.matches(SearchScope(), core.threads.value.rows, emptyMap(), listOf(value)) { shell.value.state }
    assertEquals(ref, results(page).single().ref)
    val body = page.copy(result = ThreadSearch(listOf(hit, hit.copy(quality = 1.0, messageId = null)), Seq(9999), listOf(older)))
    assertEquals(MessageId("m"), results(body).single().message)
    assertSame(before, shell.value)
    assertNull(core.threads.value.rowOf(ref))
    assertTrue(rig.host.requestsFor("orchestration.getOlderSettledThreads").isEmpty())
    rig.assertQuiet()
  }

  @Test
  fun changedSessionDropsALateReplyAndSupersededScopesCancelBeforeDispatch() = runTest {
    val first = SearchHost(EnvironmentId("env"), "Dev", SessionIdentity())
    val latest = first.copy(session = SessionIdentity())
    val hosts = MutableStateFlow(listOf(first))
    val replies = mutableListOf<SearchProgress>()
    val started = CompletableDeferred<Unit>()
    val cancelled = CompletableDeferred<Unit>()
    val job = launch {
      searchPages("query", hosts) { host, _ ->
        if (host == first) {
          started.complete(Unit)
          try { awaitCancellation() } finally { cancelled.complete(Unit) }
        }
        ThreadSearch(emptyList(), Seq(4), emptyList())
      }.collect { replies += it }
    }
    started.await()
    hosts.value = listOf(latest)
    cancelled.await()
    advanceUntilIdle()
    assertEquals(listOf(latest), replies.flatMap { it.pages }.map { it.host })
    job.cancelAndJoin()
    var calls = 0
    val rapid = launch { searchPages("before", hosts) { _, _ -> calls++; null }.collect() }
    runCurrent()
    rapid.cancelAndJoin()
    for (term in listOf(" x ", "x".repeat(201))) searchPages(term, hosts) { _, _ -> calls++; null }.first()
    assertEquals(0, calls)
  }

  @Test
  fun highlightsKeepTheOriginalOffsetsAndRecentsAreBounded() {
    assertEquals(listOf(0..3, 5..9), SearchTerms("cafe").highlights("Café cafe\u0301"))
    val recent = (1..20).fold(emptyList<String>()) { old, index -> recentSearches(old, "query $index") }
    assertEquals(8, recent.size)
    assertEquals("Query 16", recentSearches(recent, " Query 16 ").first())
    assertEquals(8, recentSearches(recent, " Query 16 ").size)
  }
}
