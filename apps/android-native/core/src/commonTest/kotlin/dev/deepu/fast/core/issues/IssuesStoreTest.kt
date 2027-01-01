package dev.deepu.fast.core.issues

import dev.deepu.fast.core.EnvironmentId
import dev.deepu.fast.core.Owner
import dev.deepu.fast.core.ProjectId
import dev.deepu.fast.core.facts.ProjectFacts
import dev.deepu.fast.core.pulls.PullRequestActor
import dev.deepu.fast.core.pulls.PullRequestLabel
import dev.deepu.fast.core.wire.WireFault
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.*
import kotlinx.serialization.json.*
import kotlin.test.*

private val laptop = IssuesHost(Owner(EnvironmentId("laptop"), 1), true, true)
private val studio = IssuesHost(Owner(EnvironmentId("studio"), 2), true, true)
private val env = laptop.owner.env
private val target = IssueRef(env, ProjectId("p"), IssueScope("github", "github.com", "garden/mobile"), "7")
private const val open = """{"category":"open","name":"In progress"}"""
private const val closed = """{"category":"closed","name":"Done","closeReason":"completed"}"""
private const val summary = """"tracker":"github","host":"github.com","scope":"garden/mobile","key":"7","displayKey":"#7",
  "projectId":"p","projectTitle":"Garden","title":"Fix search","url":"https://github.com/garden/mobile/issues/7",
  "state":$open,"author":null,"labels":[{"name":"bug","color":null}],"assignees":[{"login":"sam"}],"commentCount":1,
  "createdAt":"2026-01-01T00:00:00Z","updatedAt":"2026-02-01T00:00:00Z","closedAt":null"""
private const val comment = """{"id":"c","body":"Newest","author":null,"createdAt":"2026-03-01T00:00:00Z","url":null}"""
private const val pull = """{"repository":"garden/mobile","number":9,"title":"Search","url":"https://example.org/9",
  "state":"open","isDraft":false,"closesIssue":true}"""
private const val detail = """{$summary,"body":"  code","writable":true,"viewer":"sam","commentAudiences":true,
  "capabilities":{"assignees":true,"labels":true,"edit":true,"comment":true},"states":[$open,$closed],
  "viewerPermissions":{"assignees":true,"labels":true,"edit":true,"comment":true,"setState":true},
  "comments":[$comment],"commentsCursor":"older","events":[{"id":"c","kind":"renamed","detail":"Fix search",
  "actor":null,"createdAt":"2026-02-01T00:00:00Z"}],"linkedPullRequests":[$pull]}"""
private fun page(rows: String = "{$summary}", next: String = "{}", errors: String = "", scopes: String = "", trackers: String = "") =
  """{"entries":[$rows],"nextCursors":$next,"viewers":{},"errors":[$errors],"scopes":[$scopes],"trackers":[$trackers]}"""

private class Client(vararg hosts: IssuesHost) : IssuesTransport {
  override val hosts = MutableStateFlow(hosts.toList())
  override val projects = flowOf(emptyMap<EnvironmentId, List<ProjectFacts>>())
  val calls = mutableListOf<Pair<String, JsonObject>>()
  var list: suspend (Owner, JsonObject) -> String = { _, _ -> page() }
  var read: suspend () -> String = { detail }
  var write: suspend () -> String = { "null" }
  override fun current(owner: Owner) = hosts.value.any { it.owner == owner }
  override suspend fun request(owner: Owner, method: String, payload: String): String {
    val json = Json.parseToJsonElement(payload).jsonObject
    calls += method to json
    return when (method) {
      "issues.list" -> list(owner, json)
      "issues.detail" -> read()
      "issues.linkedThreads" -> """{"threads":[{"id":"chat","projectId":"p","title":"Search","archivedAt":null,"settled":false}]}"""
      "issues.comments" -> """{"comments":[$comment,{"id":"b","body":"Older","createdAt":"2026-01-12T00:00:00Z"}],"nextCursor":null}"""
      "issues.candidates" -> """{"assignees":[{"login":"sam","id":"42"}],"labels":[],"truncated":false}"""
      "issues.comment", "issues.update", "issues.setState" -> write()
      else -> error(method)
    }
  }
}

@OptIn(ExperimentalCoroutinesApi::class)
class IssuesStoreTest {
  private fun TestScope.store(client: Client) = IssuesStore(backgroundScope, client, StandardTestDispatcher(testScheduler))

  @Test fun changingServerFiltersRestartsPaginationAndKeepsThemOnRefreshAndMore() = runTest {
    val client = Client(laptop)
    client.list = { _, _ -> page(next = """{"garden":"page2"}""") }
    val store = store(client)
    store.open()
    runCurrent()
    val filter = IssueFilter(labels = setOf("bug", "ui"), assignee = "sam", involvement = Involvement.Authored, sort = IssueSort.Created)
    store.filter(filter)
    runCurrent()
    store.more(env)
    runCurrent()
    store.refresh()
    runCurrent()
    val calls = client.calls.drop(1).map { it.second }
    assertEquals(3, calls.size)
    assertEquals(listOf(false, true, false), calls.map { "cursors" in it })
    for (payload in calls) {
      assertEquals("""["bug","ui"]""", payload["labels"].toString())
      assertEquals(JsonPrimitive("sam"), payload["assignee"])
      assertEquals(JsonPrimitive("authored"), payload["involvement"])
      assertEquals(JsonPrimitive("created"), payload["sort"])
    }
    store.filter(filter.copy(involvement = Involvement.Mentioned, sort = IssueSort.Comments))
    runCurrent()
    val last = client.calls.last().second
    assertEquals(JsonPrimitive("mentioned"), last["involvement"])
    assertFalse("cursors" in last || "sort" in last)
  }

  @Test fun allLabelsAndExactAssigneeApplyBeforeRankingAcrossHosts() {
    val entry = IssueCodec.list(env, page()).entries.single()
    val newer = entry.copy(ref = target.copy(key = "8"), createdAt = entry.updatedAt, updatedAt = entry.createdAt,
      labels = entry.labels + PullRequestLabel("ui", null), commentCount = 2)
    val popular = entry.copy(ref = target.copy(key = "9"), commentCount = 10, updatedAt = entry.createdAt, assignees = emptyList())
    val state = IssuesState(sources = listOf(IssueSource(env, IssueCodec.list(env, page()).copy(entries = listOf(entry, newer, popular)))))
    fun keys(filter: IssueFilter) = state.rows(filter).map { it.entry.ref.key }
    assertEquals("7", keys(IssueFilter()).first())
    assertEquals("8", keys(IssueFilter(sort = IssueSort.Created)).first())
    assertEquals(listOf("9", "8", "7"), keys(IssueFilter(sort = IssueSort.Comments)))
    assertEquals(listOf("8"), keys(IssueFilter(labels = setOf("UI", "bug"), assignee = "SAM")))
    assertTrue(keys(IssueFilter(assignee = "sa")).isEmpty())
    assertTrue(keys(IssueFilter(labels = setOf("bug", "other"))).isEmpty())
  }

  @Test fun matchingKeysStayInTheirOwnWorkspaceAcrossComputers() = runTest {
    val client = Client(laptop, studio)
    fun issue(tracker: String, url: String) = summary
      .replace("https://github.com/garden/mobile/issues/7", url)
      .replace("github.com", if (tracker == "linear") "linear.app" else "atlassian.net")
      .replace("github", tracker).replace("garden/mobile", "ENG").replace("\"7\"", "\"ENG-123\"")
    val first = issue("linear", "https://linear.app/alpha/issue/ENG-123/old-title")
    val second = first.replace("/alpha/", "/beta/")
    val jira = issue("jira", "https://alpha.atlassian.net/browse/ENG-123")
    client.list = { owner, _ ->
      if (owner == laptop.owner) page("{$first},{$jira}")
      else page("{$second},{${jira.replace("alpha.", "beta.")}},{${first.replace("old-title", "new-title")}}")
    }
    val store = store(client)
    store.open()
    runCurrent()
    val rows = store.state.value.rows()
    assertEquals(4, rows.size)
    assertEquals(2, rows.single { "/alpha/" in it.entry.url }.sources.size)
    val ref = rows.single { "/beta/" in it.entry.url }.entry.ref
    assertEquals(studio.owner.env, ref.environment)
    assertFailsWith<WireFault> { IssueCodec.detail(ref, detail.replace(summary, first)) }
  }

  @Test fun labelAndAssigneeFiltersRefreshMembershipAfterWrites() = runTest {
    for (filter in listOf(IssueFilter(labels = setOf("bug")), IssueFilter(assignee = "sam"))) {
      val client = Client(laptop, studio)
      client.list = { _, request -> if ("refresh" in request) page("") else page() }
      val store = store(client)
      store.filter(filter)
      store.open()
      runCurrent()
      store.select(target)
      runCurrent()
      store.submit(if (filter.assignee == null) IssueChange.Labels(emptyList()) else IssueChange.Assign(emptyList()))
      runCurrent()
      assertEquals(2, client.calls.count { (method, payload) -> method == "issues.list" && "refresh" in payload })
      assertTrue(store.state.value.sources.all { it.page.entries.isEmpty() })
      store.exit()
    }
  }

  @Test fun reassignmentReachesComputersWithEmptyAssignedLists() = runTest {
    val trackerOnly = IssuesHost(Owner(EnvironmentId("desktop"), 3), true, true)
    val unrelated = IssuesHost(Owner(EnvironmentId("other"), 4), true, true)
    val client = Client(laptop, studio, trackerOnly, unrelated)
    val refreshed = mutableSetOf<Owner>()
    val scope = """{"projectId":"web","tracker":"github","host":"github.com","scope":"Garden/Mobile"}"""
    val tracker = """{"tracker":"github","host":"GitHub.com","configured":true}"""
    client.list = { owner, request ->
      if (request["refresh"] == JsonPrimitive(true)) {
        refreshed += owner
        if (owner == studio.owner) page().replace("sam", "jo") else page("")
      } else when (owner) {
        laptop.owner -> page()
        studio.owner -> page("", scopes = scope)
        trackerOnly.owner -> page("", trackers = tracker)
        else -> page("", trackers = tracker.replace("GitHub.com", "other.org"))
      }
    }
    val store = store(client)
    store.involvement(Involvement.Assigned)
    store.open()
    runCurrent()
    assertEquals(target, store.state.value.rows().single().entry.ref)
    store.select(target)
    runCurrent()
    store.submit(IssueChange.Assign(listOf(Assignee("jo", PullRequestActor("jo")))))
    runCurrent()
    assertEquals(setOf(laptop.owner, studio.owner, trackerOnly.owner), refreshed)
    assertEquals(studio.owner.env, store.state.value.rows().single().entry.ref.environment)
  }

  @Test fun reassignmentSupersedesTheOtherComputersPendingFirstPage() = runTest {
    val client = Client(laptop, studio)
    val firstPage = CompletableDeferred<String>()
    client.list = { owner, request ->
      when {
        owner == laptop.owner -> if ("refresh" in request) page("") else page()
        "refresh" in request -> page().replace("sam", "jo")
        else -> withContext(NonCancellable) { firstPage.await() }
      }
    }
    val store = store(client)
    store.involvement(Involvement.Assigned)
    store.open()
    runCurrent()
    assertEquals(setOf(studio.owner.env), store.state.value.loading)
    store.select(target)
    runCurrent()
    store.submit(IssueChange.Assign(listOf(Assignee("jo", PullRequestActor("jo")))))
    runCurrent()
    firstPage.complete(page(""))
    runCurrent()
    assertEquals(studio.owner.env, store.state.value.rows().single().entry.ref.environment)
    assertTrue(store.state.value.loading.isEmpty())
  }

  @Test fun unassigningRefreshesEveryComputerHoldingTheIssue() = runTest {
    val client = Client(laptop, studio)
    val store = store(client)
    store.involvement(Involvement.Assigned)
    store.open()
    runCurrent()
    assertEquals(2, store.state.value.rows().single().sources.size)
    store.select(target)
    runCurrent()
    val refreshed = mutableSetOf<Owner>()
    client.list = { owner, request ->
      if (request["refresh"] == JsonPrimitive(true)) refreshed += owner
      page("")
    }
    store.submit(IssueChange.Assign(emptyList()))
    runCurrent()
    assertTrue(store.state.value.rows().isEmpty())
    assertEquals(setOf(laptop.owner, studio.owner), refreshed)
  }

  @Test fun exactScopeAndNewestOnlineCopyWinBeforeStateFiltering() = runTest {
    val client = Client(laptop, studio)
    client.list = { owner, _ ->
      if (owner == laptop.owner) page()
      else page("{$summary}".replace("2026-02", "2026-04").replace(open, closed).replace("garden/mobile", "Garden/Mobile") +
        ",{$summary}".replace("garden/mobile", "garden/mobile-tools") + ",{$summary}".replace("github.com", "mirror.org"))
    }
    val store = store(client)
    store.refresh()
    store.select(target)
    runCurrent()
    assertTrue(client.calls.isEmpty())
    store.open()
    store.open()
    runCurrent()
    val filter = IssueFilter(null, target.scope, "BUG")
    assertEquals(2, client.calls.size)
    assertEquals(3, store.state.value.rows(IssueFilter(null)).size)
    val row = store.state.value.rows(filter).single()
    assertEquals(2, row.sources.size)
    assertEquals(studio.owner.env, row.entry.ref.environment)
    assertTrue(store.state.value.rows(filter.copy(category = IssueCategory.Open)).isEmpty())
    assertTrue(store.state.value.rows(filter.copy(projectId = ProjectId("other"))).isEmpty())
    client.hosts.value = listOf(laptop, studio.copy(online = false))
    runCurrent()
    assertEquals(target, store.state.value.rows(filter).single().entry.ref)
    store.involvement(Involvement.Mentioned)
    runCurrent()
    assertEquals(JsonPrimitive("mentioned"), client.calls.last().second["involvement"])
    assertEquals(3, client.calls.size)
  }

  @Test fun paginatesByScopeAndPreservesFailedProjectsUntilRecovery() = runTest {
    val client = Client(laptop)
    val store = store(client)
    client.list = { _, json ->
      if ("cursors" in json) page("{$summary}".replace("\"7\"", "\"8\""))
      else page(next = """{"github.com garden/mobile":"token"}""")
    }
    store.open()
    runCurrent()
    store.more(env)
    store.more(env)
    runCurrent()
    assertEquals(JsonPrimitive("token"), client.calls.last().second["cursors"]!!.jsonObject["github.com garden/mobile"])
    assertEquals(2, store.state.value.rows().size)
    client.list = { _, _ -> """{"entries":[]}""" }
    store.refresh()
    runCurrent()
    assertEquals(IssueProblem.Malformed, store.state.value.problems[env])
    assertTrue(store.state.value.rows().all { it.stale })
    client.list = { _, _ -> page("", errors = """{"projectId":"p","projectTitle":"Garden","message":"Rate limited"}""") }
    store.refresh()
    runCurrent()
    assertEquals(2, store.state.value.rows().count { it.stale })
    client.list = { _, _ -> page("") }
    store.refresh()
    runCurrent()
    assertTrue(store.state.value.rows().isEmpty())
    assertTrue(store.state.value.problems.isEmpty())
  }

  @Test fun editingOnAllKeepsLoadedPagesAndCursorsAcrossComputers() = runTest {
    val client = Client(laptop, studio)
    client.list = { _, request ->
      if ("cursors" in request) page(next = """{"scope":"third"}""")
      else page("{$summary}".replace("\"7\"", "\"8\""), next = """{"scope":"second"}""")
    }
    val store = store(client)
    store.open()
    runCurrent()
    store.more(env)
    store.more(studio.owner.env)
    runCurrent()
    store.select(target)
    runCurrent()
    client.read = { detail.replace("Fix search", "Updated") }
    store.submit(IssueChange.Edit("Updated", "Body"))
    runCurrent()
    assertEquals(4, client.calls.count { it.first == "issues.list" })
    for (source in store.state.value.sources) {
      assertEquals(2, source.page.entries.size)
      assertEquals("Updated", source.page.entries.single { it.ref.key == target.key }.title)
      assertEquals("third", source.page.nextCursors["scope"])
    }
  }

  @Test fun continuationCanRetryTheSameCursorAndClearOnlyItsError() = runTest {
    val client = Client(laptop)
    val store = store(client)
    val cursor = """{"github.com garden/mobile":"token"}"""
    val firstError = """{"projectId":"other","projectTitle":"Other","message":"Offline"}"""
    val failure = """{"projectId":"p","projectTitle":"Garden","message":"Rate limited"}"""
    client.list = { _, _ -> page(next = cursor, errors = firstError) }
    store.open()
    runCurrent()
    client.list = { _, _ -> page("", cursor, failure) }
    store.more(env)
    runCurrent()
    assertTrue(store.state.value.rows().single().stale)
    client.list = { _, _ -> page("") }
    store.more(env)
    runCurrent()
    assertFalse(store.state.value.rows().single().stale)
    val page = store.state.value.sources.single().page
    assertEquals("Other", page.errors.single().projectTitle)
    assertFalse(page.hasMore)
  }

  @Test fun lostCommentAcknowledgementRequiresSuccessfulRefreshBeforeRetry() = runTest {
    val client = Client(laptop)
    val store = store(client)
    store.open()
    runCurrent()
    store.select(target)
    runCurrent()
    val draft = IssueChange.Comment("Thanks")
    client.write = { throw IssueFailure(IssueProblem.Unconfirmed) }
    store.submit(draft)
    runCurrent()
    client.read = { error("offline") }
    store.refreshDetail()
    runCurrent()
    store.submit(draft)
    runCurrent()
    assertEquals(1, client.calls.count { it.first == "issues.comment" })
    assertEquals(IssueProblem.Unconfirmed, store.state.value.selected!!.problems[IssueSection.Write])
    client.read = { detail }
    store.refreshDetail()
    runCurrent()
    client.write = { "null" }
    store.submit(draft)
    runCurrent()
    assertEquals(2, client.calls.count { it.first == "issues.comment" })
  }

  @Test fun capsPagesAndResolvesOptionalHostFromTheTracker() {
    val rows = (1..501).joinToString(",") { "{$summary}".replace("\"7\"", JsonPrimitive(it.toString()).toString()) }
    val text = page(rows, """{"github.com garden/mobile":"cursor"}""",
      scopes = """{"projectId":"p","tracker":"github","scope":"garden/mobile"}""",
      trackers = """{"tracker":"github","host":"github.com","configured":true,"detail":null}""",
    )
    val result = IssueCodec.list(env, text)
    assertEquals(500, result.entries.size)
    assertEquals(setOf(target.scope), result.scopes[target.projectId])
    assertTrue(result.truncated)
    assertFalse(result.hasMore)
  }

  @Test fun activityDeduplicatesOverlappingPagesWithoutDroppingSameIdEvents() = runTest {
    val client = Client(laptop)
    val store = store(client)
    client.read = { detail.replace(pull, "$pull,$pull") }
    store.open()
    runCurrent()
    store.select(target)
    runCurrent()
    val view = store.state.value.selected!!
    assertTrue(view.detail!!.linkedPullRequests.single().closesIssue)
    assertEquals(env, view.threads.single().ref.environmentId)
    assertFalse("projectId" in client.calls.single { it.first == "issues.linkedThreads" }.second)
    store.moreComments()
    runCurrent()
    val updated = store.state.value.selected!!.detail!!
    assertEquals(listOf("b", "c", "c"), updated.timeline.map { it.id })
    assertNull(updated.commentsCursor)
    assertEquals(JsonPrimitive("older"), client.calls.last().second["cursor"])
    assertFailsWith<WireFault> { IssueCodec.detail(target.copy(key = "8"), detail) }
  }

  @Test fun writesUseNativeNamesCandidateIdsWholeSetsAndPreserveMarkdown() = runTest {
    val client = Client(laptop)
    val store = store(client)
    store.open()
    runCurrent()
    store.select(target)
    runCurrent()
    store.candidates("sam")
    runCurrent()
    val people = store.state.value.selected!!.candidates!!.assignees
    assertFalse("key" in client.calls.last().second)
    val done = store.state.value.selected!!.detail!!.states.last()
    val edits = listOf(
      IssueChange.Edit("A \"quote\"", "    example\n") to """{"title":"A \"quote\"","body":"    example\n"}""",
      IssueChange.Move(done) to """{"state":"Done"}""",
      IssueChange.Assign(people) to """{"assignees":["42"]}""",
      IssueChange.Labels(emptyList()) to """{"labels":[]}""",
      IssueChange.Comment("  Private") to """{"body":"  Private","audience":"internal"}""",
      IssueChange.Comment("Reply", true) to """{"body":"Reply","audience":"public"}""",
    )
    for ((index, pair) in edits.withIndex()) {
      val (change, fields) = pair
      val start = client.calls.size
      store.submit(change)
      store.submit(change)
      runCurrent()
      val (method, sent) = client.calls[start]
      val expected = Json.parseToJsonElement(fields).jsonObject
      assertEquals(Json.parseToJsonElement(target.payload()).jsonObject + expected, sent.toMap())
      assertEquals(when (change) {
        is IssueChange.Move -> "issues.setState"
        is IssueChange.Comment -> "issues.comment"
        else -> "issues.update"
      }, method)
      assertEquals(index + 1, store.state.value.selected!!.saved)
      assertEquals(1, client.calls.drop(start).count { it.first == method })
      assertEquals(JsonPrimitive(true), client.calls.drop(start).first { it.first == "issues.detail" }.second["refresh"])
    }
  }

  @Test fun rollbackThenConfirmedReadReplacesPreviewAndRespectsPermissions() = runTest {
    val client = Client(laptop)
    val store = store(client)
    store.open()
    runCurrent()
    store.select(target)
    runCurrent()
    val edit = IssueChange.Edit("Preview", "Body")
    client.write = { error("rejected") }
    store.submit(edit)
    assertEquals("Preview", store.state.value.selected!!.detail!!.entry.title)
    runCurrent()
    assertEquals("Fix search", store.state.value.selected!!.detail!!.entry.title)
    assertEquals(IssueProblem.Failed, store.state.value.selected!!.problems[IssueSection.Write])
    client.write = { "null" }
    client.read = { detail.replace("Fix search", "Confirmed").replace("\"writable\":true", "\"writable\":false") }
    client.list = { _, _ -> page().replace("Fix search", "Confirmed") }
    store.submit(edit)
    runCurrent()
    assertEquals("Confirmed", store.state.value.rows().single().entry.title)
    assertTrue(store.state.value.selected!!.readOnly)
    val count = client.calls.size
    store.submit(IssueChange.Labels(listOf(PullRequestLabel("security", null))))
    runCurrent()
    assertEquals(count, client.calls.size)
  }

  @Test fun pauseStopsObservationAndRevalidatesTheSameOwnerBeforeWrites() = runTest {
    val client = Client(laptop)
    val store = store(client)
    store.open()
    runCurrent()
    store.select(target)
    runCurrent()
    store.pause()
    runCurrent()
    assertEquals(0, client.hosts.subscriptionCount.value)
    assertFalse(store.state.value.selected!!.readOnly)
    assertEquals(target, store.state.value.selected?.ref)
    val fresh = CompletableDeferred<String>()
    client.read = { fresh.await() }
    store.open()
    runCurrent()
    store.submit(IssueChange.Comment("draft"))
    assertFalse(store.state.value.selected!!.canWrite)
    assertFalse(store.state.value.selected!!.readOnly)
    fresh.complete(detail)
    runCurrent()
    assertTrue(store.state.value.selected!!.canWrite)
    assertTrue(client.calls.none { it.first == "issues.comment" })
    store.pause()
    client.hosts.value = listOf(laptop.copy(owner = Owner(env, 3)))
    store.open()
    runCurrent()
    assertNull(store.state.value.selected)
  }

  @Test fun rePairAndExitFenceNonCooperativeRepliesAndCancelPendingWork() = runTest {
    val client = Client(laptop)
    val store = store(client)
    store.open()
    runCurrent()
    store.select(target)
    runCurrent()
    val reply = CompletableDeferred<String>()
    client.write = { withContext(NonCancellable) { reply.await() } }
    store.submit(IssueChange.Comment("draft"))
    runCurrent()
    client.hosts.value = listOf(laptop.copy(owner = Owner(env, 3)))
    runCurrent()
    assertNull(store.state.value.selected)
    store.select(target)
    runCurrent()
    reply.complete("null")
    runCurrent()
    assertEquals(0, store.state.value.selected!!.saved)
    var cancelled = false
    client.read = { try { awaitCancellation() } finally { cancelled = true } }
    store.refreshDetail()
    runCurrent()
    store.exit()
    runCurrent()
    assertTrue(cancelled)
    assertNull(store.state.value.selected)
    assertEquals(0, client.hosts.subscriptionCount.value)
  }
}
