package dev.deepu.fast.core.pulls

import dev.deepu.fast.core.EnvironmentId
import dev.deepu.fast.core.Owner
import dev.deepu.fast.core.ProjectId
import dev.deepu.fast.core.changes.Side
import dev.deepu.fast.core.engine.LinkState
import dev.deepu.fast.core.lane.HostPort
import dev.deepu.fast.core.lane.Outcome
import kotlin.test.*
import kotlinx.serialization.json.*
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
    var stats: suspend (String) -> String = { """{"stats":[]}""" }
    var account = "account"
    var routingFailure: Exception? = null
    var viewed: suspend () -> String = { """{"files":[],"truncated":false}""" }
    var detail = detailJson
    var checks = """{"state":"open","checks":[{"name":"test","status":"success"}]}"""
    val writes = mutableListOf<Pair<String, String>>()
    var reject = false
    var holdWrite = false
    var current = true
    var activity: suspend () -> String = { """{"comments":[],"commentCount":0,"commentsTruncated":false,"reviewThreads":[],"commits":[]}""" }
    override fun current(owner: Owner) = current && hosts.value.any { it.owner == owner }
    override fun projects(owner: Owner) = emptyMap<ProjectId, String>()
    override suspend fun request(owner: Owner, tag: String, payload: String): String {
      calls += owner.env to tag
      return when (tag) {
        "pullRequests.list" -> list(owner.env, payload)
        "pullRequests.listStats" -> stats(payload)
        "pullRequests.invalidate" -> "null"
        "pullRequests.routing" -> routingFailure?.let { throw it } ?: """{"accountId":"$account","host":"github.com","viewer":"pat"}"""
        "pullRequests.filesViewed" -> viewed()
        "pullRequests.detail" -> detail
        "pullRequests.activity" -> activity()
        "pullRequests.checks" -> checks
        "pullRequests.linkedThreads" -> """{"threads":[{"id":"t","projectId":"p","title":"Review"}]}"""
        "pullRequests.runAction", "pullRequests.setFilesViewed", "pullRequests.setLabels", "pullRequests.requestReviewers",
        "pullRequests.comment", "pullRequests.replyToThread", "pullRequests.submitReview", "pullRequests.setThreadResolution" -> {
          writes += tag to payload
          if (holdWrite) awaitCancellation()
          if (reject) error("denied")
          "null"
        }
        else -> error("unexpected RPC")
      }
    }
  }

  private fun TestScope.store(client: Client, diff: PullRequestDiffTransport? = null) =
    PullRequestsStore(backgroundScope, client, diff, StandardTestDispatcher(testScheduler))

  @Test fun zeroListingsWaitForMatchingStatsAndOnlyReuseTheSameRevision() = runTest {
    val client = Client(laptop)
    var page = listJson.replace("\"additions\":5", "\"additions\":0").replace("\"deletions\":2", "\"deletions\":0")
    client.list = { _, _ -> page }
    val response = CompletableDeferred<String>()
    client.stats = { response.await() }
    val store = store(client)
    store.open()
    runCurrent()
    fun row() = store.state.value.rows().single().entry
    assertFalse(row().statsLoaded)
    response.complete("""{"stats":[{"projectId":"p","host":"github.com","repository":"org/repo","number":7,"additions":14,"deletions":3}]}""")
    runCurrent()
    assertEquals(14, row().additions)
    store.refresh()
    runCurrent()
    assertEquals(3, row().deletions)
    assertEquals(1, client.calls.count { it.second == "pullRequests.listStats" })
    page = page.replace("03:00:00", "04:00:00")
    client.stats = { """{"stats":[]}""" }
    store.refresh()
    runCurrent()
    assertFalse(row().statsLoaded)
  }

  @Test fun listLoadsOnlyTheRequestedStateAndKeepsLocalFiltersLocal() = runTest {
    val requests = mutableListOf<String>()
    val client = Client(laptop)
    client.list = { _, payload ->
      requests += Json.parseToJsonElement(payload).jsonObject.getValue("state").jsonPrimitive.content
      listJson
    }
    val store = store(client)
    store.open()
    runCurrent()
    assertEquals(listOf("open"), requests)
    for (status in listOf(PullStatus.NeedsReview, PullStatus.Closed, PullStatus.Merged, PullStatus.All, PullStatus.Open)) {
      store.search(PullSearch(status = status))
      assertEquals(7, store.state.value.sources.single().page.entries.single().ref.key.number)
      runCurrent()
    }
    assertEquals(listOf("open", "closed", "merged", "all", "open"), requests)
  }

  @Test fun reopeningShowsCachedRowsWhileRefreshing() = runTest {
    val client = Client(laptop)
    val store = store(client)
    store.open()
    runCurrent()
    val cached = store.state.value.rows().single()
    store.exit()
    val next = CompletableDeferred<String>()
    client.list = { _, _ -> next.await() }
    store.open()
    runCurrent()
    assertTrue(store.state.value.loading.isEmpty())
    assertEquals(cached, store.state.value.rows().single())
    store.refresh()
    runCurrent()
    assertEquals(setOf(mac), store.state.value.loading)
    assertEquals(cached, store.state.value.rows().single())
    next.complete(page())
    runCurrent()
    assertTrue(store.state.value.rows().isEmpty())
    assertTrue(store.state.value.loading.isEmpty())
  }

  @Test fun transitioningHostStopsLoadingWhenNoSessionArrives() = runTest {
    val port = HostPort(MutableStateFlow(null), MutableStateFlow(LinkState.Connecting), {})
    val client = Client(laptop)
    client.list = { _, _ ->
      port.pullSession(write = false)
      listJson
    }
    val store = store(client)
    store.open()
    advanceTimeBy(10_000)
    assertEquals(setOf(mac), store.state.value.loading)
    runCurrent()
    assertTrue(store.state.value.loading.isEmpty())
    assertEquals(PullRequestProblem.Offline, store.state.value.problems[mac])
    client.list = { _, _ -> listJson }
    store.refresh()
    runCurrent()
    assertTrue(store.state.value.problems.isEmpty())
    assertEquals(1, store.state.value.rows().size)
  }

  private fun writable() = Client(laptop.copy(canWrite = true)).apply {
    detail = detailJson.replace(""""diff":true""", """"diff":true,"comment":true,"review":{"reply":true,"resolve":true,
      "verdicts":["comment","approve","request-changes","future"]}""").replaceFirst("{", """{"viewerPermissions":{
      "comment":true,"resolve":true,"verdicts":["comment","approve","request-changes"]},""")
    activity = { """{"comments":[],"commentCount":0,"commentsTruncated":false,"commits":[],"reviewThreads":[
      {"id":"inline","path":"Main.kt","line":2,"comments":[],"isResolved":false},
      {"id":"locked","path":"Other.kt","comments":[],"canResolve":false}],
      "overviewThreads":[{"id":"done","isResolved":true,"comments":[]}]}""" }
  }

  @Test fun reviewWritesUseTheSelectedHostHeadAndThreadAndRefreshOnce() = runTest {
    val client = writable()
    val store = store(client)
    store.open()
    store.select(target)
    runCurrent()
    val actions = listOf(PullWrite.Comment, PullWrite.Reply("inline"), PullWrite.Resolution("inline", true),
      PullWrite.Resolution("done", false)) + Verdict.entries.map { PullWrite.Review(it, "sha") }
    for (action in actions) {
      val body = if (action is PullWrite.Review && action.verdict == Verdict.Approve) "" else "Fix \"this\"\nplease"
      repeat(2) { store.write(target, action, body) }
      runCurrent()
      val (method, raw) = client.writes.last()
      assertEquals(action.method, method)
      val input = Json.parseToJsonElement(raw).jsonObject
      assertEquals("account", input.getValue("expectedAccountId").jsonPrimitive.content)
      assertEquals("p", input.getValue("projectId").jsonPrimitive.content)
      assertEquals("org/repo", input.getValue("repository").jsonPrimitive.content)
      assertEquals(7, input.getValue("number").jsonPrimitive.int)
      if (action !is PullWrite.Resolution) assertEquals(body, input.getValue("body").jsonPrimitive.content)
      when (action) {
        is PullWrite.Review -> {
          assertEquals("sha", input.getValue("expectedHeadSha").jsonPrimitive.content)
          assertEquals(action.verdict.wire, input.getValue("verdict").jsonPrimitive.content)
          assertTrue(input.getValue("comments").jsonArray.isEmpty())
        }
        is PullWrite.Resolution -> {
          assertEquals(action.thread, input.getValue("threadId").jsonPrimitive.content)
          assertEquals(action.resolved, input.getValue("resolved").jsonPrimitive.boolean)
          assertFalse("body" in input)
        }
        is PullWrite.Reply -> assertEquals("inline", input.getValue("threadId").jsonPrimitive.content)
        else -> Unit
      }
    }
    assertEquals(actions.size, client.writes.size)
    assertEquals(actions.size + 1, client.calls.count { it.second == "pullRequests.activity" })
  }

  @Test fun rejectsMissingOrRevokedPermissionsStaleHeadsAndInvalidBodies() = runTest {
    val client = writable()
    val store = store(client)
    store.open()
    store.select(target)
    runCurrent()
    store.write(target, PullWrite.Comment, "  ")
    store.write(target, PullWrite.Comment, "x".repeat(65537))
    store.write(target, PullWrite.Reply("missing"), "body")
    store.write(target, PullWrite.Resolution("locked", true))
    store.write(target, PullWrite.Resolution("inline", false))
    store.write(target, PullWrite.Review(Verdict.Approve, "old"))
    store.write(target, PullWrite.Review(Verdict.RequestChanges, "sha"))
    client.detail = client.detail.replaceFirst(""""comment":true""", """"comment":false""")
      .replaceFirst(""""verdicts":["comment","approve","request-changes"]""", """"verdicts":["comment"]""")
    store.refreshDetail()
    runCurrent()
    store.write(target, PullWrite.Review(Verdict.Approve, "sha"))
    store.write(target, PullWrite.Comment, "hello")
    store.write(target, PullWrite.Reply("inline"), "hello")
    client.hosts.value = listOf(laptop)
    runCurrent()
    store.write(target, PullWrite.Resolution("inline", true))
    runCurrent()
    assertTrue(client.writes.isEmpty())
    assertFalse(store.state.value.selected!!.writing)
  }

  @Test fun uncertainReviewCannotBeResentUntilDetailAndActivityRefreshSuccessfully() = runTest {
    val client = writable()
    val host = client.hosts.value.single()
    val store = store(client)
    store.open()
    store.select(target)
    runCurrent()
    val action = PullWrite.Review(Verdict.Comment, "sha")
    store.compose(action)
    store.edit("First")
    client.holdWrite = true
    store.write(target, action, "First")
    runCurrent()
    client.hosts.value = listOf(host.copy(online = false))
    runCurrent()
    client.holdWrite = false
    client.hosts.value = listOf(host)
    runCurrent()
    val retry = action.copy(verdict = Verdict.RequestChanges)
    store.compose(retry)
    store.edit("Revised")
    store.write(target, retry, "Revised")
    runCurrent()
    assertEquals(PullRequestProblem.Unconfirmed, store.state.value.selected?.writeError)
    assertEquals(1, client.writes.size)
    val activity = client.activity
    client.activity = { "[]" }
    store.refreshDetail()
    runCurrent()
    assertTrue(store.state.value.selected!!.needsRefresh)
    store.write(target, retry, "Revised")
    runCurrent()
    assertEquals(1, client.writes.size)
    client.activity = activity
    store.refreshDetail()
    store.write(target, retry, "Revised")
    runCurrent()
    val view = assertNotNull(store.state.value.selected)
    assertEquals(1, client.writes.size)
    assertEquals(retry, view.draft)
    assertEquals("Revised", view.body)
    assertNull(view.writeError)
    assertEquals(DraftStatus.CheckDiscussion, view.draftStatus)
    store.write(target, retry, view.body)
    runCurrent()
    assertEquals(1, client.writes.size)
    store.resumeDraft()
    store.write(target, retry, view.body)
    runCurrent()
    assertEquals(2, client.writes.size)
  }

  @Test fun olderIdenticalCommentCannotConfirmSubmissionWithoutInitialActivity() = runTest {
    val client = writable()
    client.activity = { awaitCancellation() }
    val store = store(client)
    store.open()
    store.select(target)
    runCurrent()
    assertNull(store.state.value.selected?.activity)
    store.compose(PullWrite.Comment)
    store.edit("Thanks")
    client.holdWrite = true
    store.write(target, PullWrite.Comment, "Thanks")
    runCurrent()
    val host = client.hosts.value.single()
    client.hosts.value = listOf(host.copy(online = false))
    runCurrent()
    client.hosts.value = listOf(host)
    runCurrent()
    assertEquals(PullRequestProblem.Unconfirmed, store.state.value.selected?.writeError)
    client.activity = { """{"comments":[{"id":"older","kind":"issue-comment","author":{"login":"pat"},"body":"Thanks"}],
      "commentCount":1,"commentsTruncated":false,"reviewThreads":[],"commits":[]}""" }
    store.refreshDetail()
    runCurrent()
    val view = assertNotNull(store.state.value.selected)
    assertEquals(DraftStatus.CheckDiscussion, view.draftStatus)
    assertEquals(PullWrite.Comment, view.draft)
    assertEquals("Thanks", view.body)
    assertEquals(0, view.sent)
  }

  @Test fun refreshRecognizesTheSubmittedReviewWithoutDiscardingLaterEdits() = runTest {
    for (verdict in Verdict.entries) {
      val client = writable()
      val host = client.hosts.value.single()
      val store = store(client)
      store.open()
      store.select(target)
      runCurrent()
      val action = PullWrite.Review(verdict, "sha")
      val body = if (verdict == Verdict.Approve) "" else "Please test"
      store.compose(action)
      store.edit(body)
      client.holdWrite = true
      store.write(target, action, body)
      runCurrent()
      client.hosts.value = listOf(host.copy(online = false))
      runCurrent()
      client.hosts.value = listOf(host)
      runCurrent()
      assertEquals(PullRequestProblem.Unconfirmed, store.state.value.selected?.writeError)
      val state = when (verdict) {
        Verdict.Approve -> "APPROVED"
        Verdict.RequestChanges -> "CHANGES_REQUESTED"
        Verdict.Comment -> "COMMENTED"
      }
      client.activity = { """{"comments":[{"id":"posted","kind":"review","reviewState":"$state","author":{"login":"Pat"},
        "body":"$body"}],"commentCount":1,"commentsTruncated":false,"reviewThreads":[],"commits":[]}""" }
      store.refreshDetail()
      val edited = verdict == Verdict.Comment
      if (edited) store.edit("More detail")
      runCurrent()
      val view = assertNotNull(store.state.value.selected)
      assertEquals(DraftStatus.AlreadyPosted, view.draftStatus)
      assertNull(view.writeError)
      assertEquals(if (edited) action else null, view.draft)
      assertEquals(if (edited) "More detail" else "", view.body)
      if (!edited) store.write(target, action, body)
      runCurrent()
      assertEquals(1, client.writes.size)
      store.close()
    }
  }

  @Test fun refreshChecksOnlyNewRepliesInTheSelectedThreadByThisViewer() = runTest {
    val client = writable()
    val old = """{"id":"old","author":{"login":"pat"},"body":"Done"}"""
    var replies = old
    client.activity = { """{"comments":[],"commentCount":0,"commentsTruncated":false,"commits":[],"reviewThreads":[
      {"id":"inline","comments":[$replies]},{"id":"other","comments":[{"id":"elsewhere","author":{"login":"pat"},"body":"Done"}]}]}""" }
    val store = store(client)
    store.open()
    store.select(target)
    runCurrent()
    val action = PullWrite.Reply("inline")
    store.compose(action)
    store.edit("Done")
    client.reject = true
    store.write(target, action, "Done")
    runCurrent()
    replies = """$old,{"id":"new","author":{"login":"sam"},"body":"Done"}"""
    store.refreshDetail()
    runCurrent()
    assertEquals(DraftStatus.CheckDiscussion, store.state.value.selected?.draftStatus)
    store.write(target, action, "Done")
    runCurrent()
    assertEquals(1, client.writes.size)
    replies += """,{"id":"mine","author":{"login":"pat"},"body":"Done"}"""
    store.refreshDetail()
    runCurrent()
    assertEquals(DraftStatus.AlreadyPosted, store.state.value.selected?.draftStatus)
    assertNull(store.state.value.selected?.draft)
  }

  @Test fun failedCommentKeepsDraftAcrossVisitsAndCannotLeakToAReplacementHost() = runTest {
    val client = writable()
    client.reject = true
    val store = store(client)
    store.open()
    val options = PullSearch("#7", PullStatus.All, mac, key.repositoryKey, PullFilters(PullInvolvement.Author))
    store.search(options)
    store.select(target)
    store.tab(PullTab.Discussion)
    runCurrent()
    store.compose(PullWrite.Comment)
    store.edit("hello")
    store.write(target, PullWrite.Comment, "hello")
    runCurrent()
    assertEquals(PullRequestProblem.Failed, store.state.value.selected?.writeError)
    store.exit()
    store.open()
    runCurrent()
    assertEquals(PullTab.Discussion, store.state.value.selected?.tab)
    assertEquals("hello", store.state.value.selected?.body)
    assertEquals(options, store.state.value.search)
    client.hosts.value = listOf(laptop.copy(online = false, canWrite = true))
    runCurrent()
    assertFalse(store.state.value.selected!!.access.comment)
    client.hosts.value = listOf(laptop.copy(canWrite = true))
    runCurrent()
    assertTrue(store.state.value.selected!!.access.comment)
    assertEquals("hello", store.state.value.selected?.body)
    assertEquals(1, client.writes.size)
    client.hosts.value = listOf(laptop.copy(owner = Owner(mac, 2)))
    runCurrent()
    assertNull(store.state.value.selected)
  }

  @Test fun forgejoInvolvementFiltersEachComputersViewerBeforeCombiningRows() = runTest {
    val client = Client(laptop, desktop)
    val forge = listJson.replace("github.com", "codeberg.org", ignoreCase = true).replace("github", "forgejo")
    client.list = { env, _ ->
      if (env == mac) forge.replace("\"pat\"", "\"sam\"").replace("\"viewerReviewRequested\":true", "\"viewerReviewRequested\":false")
      else forge
    }
    val store = store(client)
    store.open()
    runCurrent()
    assertEquals(2, store.state.value.rows().single().sources.size)
    for (involvement in listOf(PullInvolvement.Author, PullInvolvement.Reviewer)) {
      store.search(PullSearch(filters = PullFilters(involvement)))
      runCurrent()
      val row = store.state.value.rows().single()
      assertEquals(msi, row.sources.single().environment)
      assertEquals("pat", row.entry.viewer)
      assertTrue(store.state.value.rows(PullRequestFilter(computer = mac)).isEmpty())
    }
    val entry = store.state.value.rows().single().entry
    assertFalse(PullFilters(PullInvolvement.Author).matches(entry.copy(viewer = null)))
    assertTrue(PullFilters(PullInvolvement.Reviewer).matches(entry.copy(viewer = null)))
  }

  @Test fun filtersUseOnlySupportedWireQualifiersAndExactLookupFindsUnlistedNumbers() = runTest {
    val client = Client(laptop)
    val requests = mutableListOf<String>()
    client.list = { _, payload -> requests.add(payload); listJson }
    val store = store(client)
    store.open()
    runCurrent()
    store.search(PullSearch(filters = PullFilters(PullInvolvement.Reviewer, true, ChecksState.Failing, "bug")))
    runCurrent()
    val input = Json.parseToJsonElement(requests.last()).jsonObject
    assertEquals("reviewing", input.getValue("involvement").jsonPrimitive.content)
    assertEquals(Json.parseToJsonElement("""{"draft":"only","checks":"failing","labels":[["bug"]]}"""), input["filters"])
    val source = store.state.value.sources.single()
    val entry = source.page.entries.single()
    assertTrue(PullFilters(drafts = true, checks = ChecksState.Pending, label = "Bug").matches(entry))
    assertFalse(PullFilters(checks = ChecksState.Failing).matches(entry))
    assertFalse(PullFilters(label = "feature").matches(entry))
    assertFalse(PullFilters(checks = ChecksState.Pending).parameters().contains("pending"))
    for (query in listOf("https://github.com/org/repo/pull/72/files#x", "#72", "72")) {
      val lookup = assertNotNull(pullLookup(query))
      assertFalse(lookup.matches(entry))
      assertEquals(72, source.lookups(lookup, null).single().key.number)
    }
    assertTrue(source.lookups(pullLookup("https://other.example/org/repo/pulls/7")!!, null).isEmpty())
    assertNull(pullLookup("#0"))
  }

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
    assertEquals(listOf("""{"state":"open","limit":30}""", """{"state":"open","limit":60}"""), requests)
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

  @Test fun headChangeDropsLoadedFilesAndCancelsLatePagesWithoutRetargetingApproval() = runTest {
    val client = writable()
    val release = CompletableDeferred<Unit>()
    val store = store(client) {
      if (it.cursor != null) withContext(NonCancellable) { release.await() }
      """{"patch":"","nextCursor":"more"}"""
    }
    store.open()
    store.select(target)
    runCurrent()
    store.files()
    runCurrent()
    val original = assertNotNull(store.state.value.selected?.diff)
    store.refreshDetail()
    runCurrent()
    assertSame(original, store.state.value.selected?.diff)
    store.files(cursor = "more")
    runCurrent()
    assertTrue(PullRequestSection.Files in store.state.value.selected!!.loading)
    val approval = PullWrite.Review(Verdict.Approve, "sha")
    store.compose(approval)
    store.edit("Reviewed")
    client.detail = client.detail.replace("\"sha\"", "\"next\"")
    store.refreshDetail()
    runCurrent()
    release.complete(Unit)
    runCurrent()
    val view = assertNotNull(store.state.value.selected)
    assertEquals("next", view.detail?.headSha)
    assertNull(view.diff)
    assertFalse(PullRequestSection.Files in view.loading)
    assertEquals("Reviewed", view.body)
    assertFalse(approval.allowed(view))
    store.write(target, approval)
    runCurrent()
    assertTrue(client.writes.isEmpty())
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
    store.dismiss()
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

  @Test fun reconnectReloadsTheFirstPageBeforeContinuing() = runTest {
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
    assertEquals(3, client.calls.count { it.second == "pullRequests.list" })
    assertEquals(setOf(1, 2), store.state.value.rows().map { it.entry.key.number }.toSet())
    assertFalse(store.state.value.rows().any { it.stale })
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

  private fun managing() = writable().apply {
    val permissions = """"actions":["merge","draft","close","update-branch","enable-auto-merge","reopen","ready"],
      "updateMethods":["rebase"],"labels":true"""
    detail = detail.replace(""""isDraft":true""", """"isDraft":false""")
      .replace(""""viewerPermissions":{""", """"viewerPermissions":{$permissions,"requestReviewers":true,""")
      .replace(""""diff":true""", """"diff":true,$permissions,"mergeMethods":["merge","squash","rebase"],
        "viewedFiles":"host","reviewers":{"request":true,"listCandidates":true}""")
      .replace(""""reply":true""", """"reply":true,"inlineComment":true""")
      .replaceFirst("{", """{"autoMergeEnabled":false,"mergeCapabilities":{"merge":true,"squash":true,"rebase":false},""")
  }

  @Test fun inlinePositionsPreserveRenamesSidesAndWhitespaceOnTheReviewedCommit() = runTest {
    val client = managing()
    val store = store(client)
    store.open()
    store.select(target)
    runCurrent()
    val view = store.state.value.selected!!
    val pinned = assertNotNull(view.target)
    fun note(old: Int?, new: Int?, side: Side) =
      InlineComment(InlineAnchor(pinned, "new.kt", "old.kt", old, new, side), "  check \"here\"\n")
    val notes = listOf(note(null, 5, Side.New), note(4, null, Side.Old), note(8, 9, Side.Old), note(8, 9, Side.New))
    val review = PullWrite.Review(Verdict.RequestChanges, "sha", notes)
    assertFalse(review.copy(headSha = "other").allowed(view))
    assertFalse(review.allowed(view.copy(canWrite = false)))
    assertFalse(review.allowed(view.copy(detail = view.detail!!.copy(accountId = "other"))))
    store.write(target, review)
    runCurrent()
    val input = Json.parseToJsonElement(client.writes.single().second).jsonObject
    assertEquals("sha", input.getValue("expectedHeadSha").jsonPrimitive.content)
    assertEquals("account", input.getValue("expectedAccountId").jsonPrimitive.content)
    val comments = input.getValue("comments").jsonArray
    assertEquals(Json.parseToJsonElement("""[{"kind":"added","newLine":5},{"kind":"deleted","oldLine":4},
      {"kind":"context","oldLine":8,"newLine":9,"side":"left"},{"kind":"context","oldLine":8,"newLine":9,"side":"right"}]"""),
      JsonArray(comments.map { it.jsonObject.getValue("position") }))
    comments.forEach {
      assertEquals("old.kt", it.jsonObject.getValue("oldPath").jsonPrimitive.content)
      assertEquals("new.kt", it.jsonObject.getValue("path").jsonPrimitive.content)
      assertEquals(notes.first().body, it.jsonObject.getValue("body").jsonPrimitive.content)
    }
  }

  @Test fun onlyPermittedMethodsAndStateTransitionsReachTheActionRpc() = runTest {
    val client = managing()
    val store = store(client)
    store.open()
    store.select(target)
    runCurrent()
    val view = store.state.value.selected!!
    val pinned = assertNotNull(view.target)
    val merge = PullWrite.Action(pinned, PullAction.Merge, PullMethod.Squash)
    assertFalse(merge.copy(choice = PullMethod.Rebase).allowed(view))
    assertFalse(merge.copy(choice = null).allowed(view))
    assertFalse(merge.copy(target = pinned.copy(ref = target.copy(environment = msi))).allowed(view))
    assertFalse(merge.allowed(view.copy(canWrite = false)))
    assertFalse(PullWrite.Action(pinned, PullAction.Ready).allowed(view))
    assertFalse(PullWrite.Action(pinned, PullAction.Reopen).allowed(view))
    val actions = listOf(merge, PullWrite.Action(pinned, PullAction.UpdateBranch, PullMethod.Rebase),
      PullWrite.Action(pinned, PullAction.EnableAutoMerge, PullMethod.Merge), PullWrite.Action(pinned, PullAction.Draft),
      PullWrite.Action(pinned, PullAction.Close))
    for (action in actions) {
      store.write(target, action)
      runCurrent()
    }
    assertEquals(actions.size, client.writes.size)
    actions.zip(client.writes).forEach { (action, sent) ->
      assertEquals("pullRequests.runAction", sent.first)
      val input = Json.parseToJsonElement(sent.second).jsonObject
      assertEquals(action.action.wire, input.getValue("action").jsonPrimitive.content)
      assertEquals("sha", input.getValue("expectedHeadSha").jsonPrimitive.content)
      assertEquals("account", input.getValue("expectedAccountId").jsonPrimitive.content)
      assertEquals(action.choice?.wire, input[if (action.action == PullAction.UpdateBranch) "updateMethod" else "mergeMethod"]?.jsonPrimitive?.content)
      assertFalse("body" in input)
    }
  }

  @Test fun preflightRefusesChangedHeadAccountBaseAndRevokedViewerPermission() = runTest {
    for (change in listOf("head", "account", "base", "permission")) {
      val client = managing()
      val store = store(client)
      store.open()
      store.select(target)
      runCurrent()
      val action = PullWrite.Action(store.state.value.selected!!.target!!, PullAction.Merge, PullMethod.Merge)
      when (change) {
        "head" -> client.detail = client.detail.replace("\"sha\"", "\"new\"")
        "account" -> client.account = "another"
        "base" -> client.detail = client.detail.replace("\"main\"", "\"release\"")
        "permission" -> client.detail = client.detail.replaceFirst(""""actions":["merge",""", """"actions":[""")
      }
      store.write(target, action)
      runCurrent()
      assertTrue(client.writes.isEmpty())
      assertEquals(if (change == "permission") PullRequestProblem.Denied else PullRequestProblem.Stale,
        store.state.value.selected?.writeError)
      store.close()
    }
  }

  @Test fun preflightAppliesClosedOrMergedStateInsteadOfReportingDenied() = runTest {
    for (state in listOf(PullRequestState.Closed, PullRequestState.Merged)) {
      val client = managing()
      val store = store(client)
      store.open()
      store.select(target)
      runCurrent()
      client.detail = client.detail.replace(""""state":"open"""", """"state":"${state.name.lowercase()}"""")
      store.write(target, PullWrite.Review(Verdict.Approve, "sha"))
      runCurrent()
      val view = assertNotNull(store.state.value.selected)
      assertEquals(state, view.detail?.entry?.state)
      assertEquals(PullRequestProblem.Stale, view.writeError)
      assertTrue(view.needsRefresh)
      assertTrue(view.access.verdicts.isEmpty())
      assertTrue(client.writes.isEmpty())
      store.close()
    }
  }

  @Test fun lostMergeAndCloseResponsesNeverReplayOnReconnectOrRefresh() = runTest {
    for (action in listOf(PullAction.Merge, PullAction.Close)) {
      val client = managing()
      val host = client.hosts.value.single()
      val store = store(client)
      store.open()
      store.select(target)
      runCurrent()
      val write = PullWrite.Action(store.state.value.selected!!.target!!, action, PullMethod.Merge.takeIf { action == PullAction.Merge })
      client.holdWrite = true
      store.write(target, write)
      runCurrent()
      client.hosts.value = listOf(host.copy(online = false))
      runCurrent()
      client.holdWrite = false
      client.hosts.value = listOf(host)
      runCurrent()
      assertEquals(PullRequestProblem.Unconfirmed, store.state.value.selected?.writeError)
      store.write(target, write)
      runCurrent()
      store.refreshDetail()
      runCurrent()
      assertEquals(1, client.writes.size)
      store.close()
    }
  }

  private val patch = """{"patch":"diff --git a/a b/a\n@@ -1 +1 @@\n-old\n+new\n"}"""

  @Test fun initialRoutingFailureSurfacesUntilTheProviderConfirmsRoutingIsUnsupported() = runTest {
    val client = writable().apply {
      detail = detail.replace("github", "azure-devops")
      routingFailure = IllegalStateException("temporary")
    }
    val store = store(client)
    store.open()
    store.select(target.copy(key = key.copy(host = "azure-devops.com")))
    runCurrent()
    val failed = store.state.value.selected!!
    assertNotNull(failed.detail)
    assertFalse(failed.access.comment)
    assertNull(failed.target)

    client.routingFailure = Outcome.Refused("PullRequestUnavailableError", null)
      .saying("""{"reason":"provider-unsupported"}""").pullFailure()
    store.refreshDetail()
    runCurrent()
    val recovered = store.state.value.selected!!
    assertTrue(recovered.detail!!.routingUnsupported)
    assertTrue(recovered.access.comment)
  }

  @Test fun transientRoutingFailurePreservesReviewStateAndBlocksWritesUntilRecovery() = runTest {
    val client = managing()
    val store = store(client) { patch }
    store.open()
    store.select(target)
    runCurrent()
    store.files()
    store.loadViewed()
    runCurrent()
    val view = store.state.value.selected!!
    val anchor = InlineAnchor(view.target!!, "a", null, null, 1, Side.New)
    store.inline(anchor, "draft")
    client.routingFailure = IllegalStateException("temporary")
    store.refreshDetail()
    runCurrent()
    val failed = store.state.value.selected!!
    assertSame(view.diff, failed.diff)
    assertSame(view.viewed, failed.viewed)
    assertEquals("draft", failed.inlineComments.single().body)
    assertFalse(failed.access.comment)
    store.write(target, PullWrite.Comment, "blocked")
    runCurrent()
    assertTrue(client.writes.isEmpty())
    client.routingFailure = null
    store.refreshDetail()
    runCurrent()
    assertTrue(store.state.value.selected!!.canAnnotate)
    assertEquals(anchor, store.state.value.selected!!.inlineComments.single().anchor)
  }

  @Test fun stalePatchCannotAnchorCommentsUntilReloadedForTheDisplayedHead() = runTest {
    val client = managing()
    var revision = "old"
    val store = store(client) { patch.replaceFirst("{", """{"headSha":"$revision",""") }
    store.open()
    store.select(target)
    runCurrent()
    val anchor = InlineAnchor(store.state.value.selected!!.target!!, "a", null, null, 1, Side.New)
    store.files()
    runCurrent()
    store.inline(anchor, "stale")
    assertTrue(store.state.value.selected!!.inlineComments.isEmpty())
    assertEquals(PullRequestProblem.Stale, store.state.value.selected!!.problems[PullRequestSection.Files])
    revision = "sha"
    store.files()
    runCurrent()
    assertEquals("sha", store.state.value.selected!!.diff?.headSha)
    store.inline(anchor, "current")
    assertEquals("current", store.state.value.selected!!.inlineComments.single().body)
  }

  @Test fun unversionedPatchRequiresTheSameHeadAfterFetching() = runTest {
    val client = managing()
    val store = store(client) {
      client.detail = client.detail.replace("\"sha\"", "\"next\"")
      patch
    }
    store.open()
    store.select(target)
    runCurrent()
    store.files()
    runCurrent()
    val view = store.state.value.selected!!
    assertEquals(PullRequestProblem.Stale, view.problems[PullRequestSection.Files])
    assertFalse(view.canAnnotate)
    assertNull(view.diff)
  }

  @Test fun inlineLimitStillAllowsEditingAndRemovingExistingDrafts() = runTest {
    val lines = (1..101).joinToString("") { "+line $it\n" }
    val store = store(managing()) {
      val patch = "diff --git a/a b/a\n@@ -0,0 +1,101 @@\n$lines"
      """{"patch":${JsonPrimitive(patch)}}"""
    }
    store.open()
    store.select(target)
    runCurrent()
    store.files()
    runCurrent()
    val pinned = store.state.value.selected!!.target!!
    fun anchor(line: Int) = InlineAnchor(pinned, "a", null, null, line, Side.New)
    for (line in 1..101) store.inline(anchor(line), "draft")
    assertEquals(100, store.state.value.selected!!.inlineComments.size)
    store.inline(anchor(1), "changed")
    assertEquals("changed", store.state.value.selected!!.inlineComments.single { it.anchor == anchor(1) }.body)
    store.inline(anchor(1), null)
    store.inline(anchor(101), "new")
    assertEquals(100, store.state.value.selected!!.inlineComments.size)
    assertEquals("new", store.state.value.selected!!.inlineComments.last().body)
  }

  @Test fun lateViewedReadCannotUndoSuccessfulToggle() = runTest {
    val client = managing()
    val store = store(client) { patch }
    store.open()
    store.select(target)
    runCurrent()
    store.files()
    store.loadViewed()
    runCurrent()
    val late = CompletableDeferred<String>()
    client.viewed = { withContext(NonCancellable) { late.await() } }
    store.loadViewed()
    runCurrent()
    val view = store.state.value.selected!!
    assertTrue(PullRequestSection.Viewed in view.loading)
    store.write(target, PullWrite.Viewed(view.target!!, "a", true))
    runCurrent()
    assertEquals(setOf("a"), store.state.value.selected?.viewed)
    late.complete("""{"files":[]}""")
    runCurrent()
    assertEquals(setOf("a"), store.state.value.selected?.viewed)
    assertFalse(PullRequestSection.Viewed in store.state.value.selected!!.loading)
  }

  @Test fun reopeningTheSamePullKeepsInlineDraftsViewedFilesAndThePendingSubmission() = runTest {
    val client = managing()
    val store = store(client) { patch }
    store.open()
    store.select(target)
    runCurrent()
    store.files()
    store.loadViewed()
    runCurrent()
    val pinned = store.state.value.selected!!.target!!
    store.inline(InlineAnchor(pinned, "a", null, null, 1, Side.New), "draft")
    store.write(target, PullWrite.Viewed(pinned, "a", true))
    runCurrent()
    client.holdWrite = true
    store.write(target, PullWrite.Comment, "pending")
    runCurrent()
    val before = store.state.value.selected!!
    assertTrue(before.writing)
    assertEquals("draft", before.inlineComments.single().body)
    assertEquals(setOf("a"), before.viewed)
    store.select(target)
    store.select(target.copy(key = target.key.copy(repository = "ORG/REPO")))
    runCurrent()
    assertSame(before, store.state.value.selected)
    assertEquals(2, client.writes.size)
  }

  @Test fun viewedFilesAndInlineDraftsAreScopedToOneReviewedHead() = runTest {
    val client = managing()
    val store = store(client) { patch }
    store.open()
    store.select(target)
    runCurrent()
    store.files()
    store.loadViewed()
    runCurrent()
    val pinned = store.state.value.selected!!.target!!
    val anchor = InlineAnchor(pinned, "a", null, null, 1, Side.New)
    store.inline(anchor, "draft")
    store.inline(anchor, "edited")
    assertEquals("edited", store.state.value.selected!!.inlineComments.single().body)
    store.write(target, PullWrite.Viewed(pinned, "a", true))
    runCurrent()
    assertEquals(setOf("a"), store.state.value.selected?.viewed)
    assertEquals(Json.parseToJsonElement("""[{"path":"a","viewed":true}]"""),
      Json.parseToJsonElement(client.writes.single().second).jsonObject["files"])
    client.detail = client.detail.replace("\"sha\"", "\"next\"")
    store.refreshDetail()
    runCurrent()
    val refreshed = store.state.value.selected!!
    assertNull(refreshed.viewed)
    assertEquals("edited", refreshed.outdatedInlineComments.single().body)
    store.inline(anchor, null)
    assertTrue(store.state.value.selected!!.inlineComments.isEmpty())
    assertFalse(PullWrite.Viewed(pinned, "a", false).allowed(refreshed))
  }

  @Test fun labelAndTeamChangesUseHostIdsAndTheInverseOfTheCurrentState() = runTest {
    val client = managing()
    val store = store(client)
    store.open()
    store.select(target)
    runCurrent()
    val pinned = store.state.value.selected!!.target!!
    val label = PullRequestCodec.candidates("""{"candidates":[{"name":"fix","isApplied":true}]}""", false).items.single()
    val team = PullRequestCodec.candidates("""{"candidates":[{"login":"tools","kind":"team","id":"team-id","isRequested":false}]}""", true).items.single()
    for (item in listOf(label, team)) {
      store.write(target, PullWrite.Change(pinned, item))
      runCurrent()
    }
    assertEquals(listOf("pullRequests.setLabels", "pullRequests.requestReviewers"), client.writes.map { it.first })
    val (first, second) = client.writes.map { Json.parseToJsonElement(it.second).jsonObject }
    assertEquals(JsonArray(listOf(JsonPrimitive("fix"))), first["labels"])
    assertEquals(JsonPrimitive(false), first["applied"])
    assertEquals(Json.parseToJsonElement("""[{"id":"team-id","kind":"team"}]"""), second["reviewers"])
    assertEquals(JsonPrimitive(true), second["requested"])
  }
}
