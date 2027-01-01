package dev.deepu.fast.app.inbox

import android.graphics.Bitmap
import android.graphics.Canvas
import androidx.activity.ComponentActivity
import androidx.compose.runtime.*
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.*
import androidx.lifecycle.ViewModelProvider
import dev.deepu.fast.app.pulls.PullsModel
import dev.deepu.fast.core.pulls.PullWrite
import dev.deepu.fast.core.pulls.Verdict
import dev.deepu.fast.app.nav.Route
import dev.deepu.fast.app.nav.ThreadAnchor
import dev.deepu.fast.app.nav.WarmHandles
import dev.deepu.fast.app.theme.FastThemeProvider
import dev.deepu.fast.app.thread.ThreadScreen
import dev.deepu.fast.app.ui.ProvideTicker
import dev.deepu.fast.core.RuntimeRequestId
import dev.deepu.fast.core.ThreadRef
import dev.deepu.fast.core.domain.PendingRequest
import dev.deepu.fast.core.domain.RequestKind
import dev.deepu.fast.core.domain.Timestamp
import dev.deepu.fast.core.present.AskingChild
import dev.deepu.fast.core.present.Attention
import dev.deepu.fast.core.present.ThreadListSection
import dev.deepu.fast.core.present.ThreadStatus
import dev.deepu.fast.core.runtime.ChildRequests
import dev.deepu.fast.core.fakehost.FakeHost
import dev.deepu.fast.core.fakehost.CommandLedger
import dev.deepu.fast.core.fakehost.Reply
import kotlinx.serialization.json.Json
import dev.deepu.fast.core.present.FoldKind
import dev.deepu.fast.core.present.RunFoldRow
import dev.deepu.fast.core.present.WaitingSignal
import dev.deepu.fast.core.runtime.T3Core
import dev.deepu.fast.core.runtime.ThreadHandle
import dev.deepu.fast.core.MessageId
import dev.deepu.fast.core.ItemId
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import dev.deepu.fast.app.AppRig
import dev.deepu.fast.app.home.PairedProjects
import dev.deepu.fast.app.home.HomeItem
import dev.deepu.fast.app.home.homeItems
import dev.deepu.fast.core.net.string
import dev.deepu.fast.core.search.SearchScope
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.RuleChain
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], qualifiers = "w360dp-h800dp-xhdpi")
class InboxFlowTest {
  private val compose = createAndroidComposeRule<ComponentActivity>()
  private val app = AppRig(compose)
  @get:Rule val rules: RuleChain = RuleChain.outerRule(compose).around(app)

  private fun openAt(anchor: ThreadAnchor, prepare: () -> Unit = {}, consumed: () -> Unit) {
    val ref = app.pair("Fix scroll jump")
    prepare()
    compose.setContent {
      var route by remember { mutableStateOf(Route.Thread("1", ref, anchor)) }
      FastThemeProvider(false) {
        ThreadScreen(
          app.core, remember { WarmHandles(app.core) }, route, remember { mutableIntStateOf(0) }, null,
          {}, {}, {}, {}, {}, onAnchorConsumed = { consumed(); route = route.copy(anchor = null) },
        )
      }
    }
  }

  private fun draw() {
    compose.runOnIdle {
      val view = compose.activity.window.decorView
      val frame = Bitmap.createBitmap(view.width, view.height, Bitmap.Config.ARGB_8888)
      view.draw(Canvas(frame))
      frame.recycle()
    }
  }

  private fun visited() = synchronized(app.world) { app.world.ledger.committed.values.any { it.string("type") == "thread.visit" } }

  @Test
  fun missingMessageDoesNotVisitUntilReaderDismissesTheNotice() {
    var consumed = 0
    openAt(ThreadAnchor.Message(MessageId("thread-2-ai-1"))) { consumed++ }
    app.waitFor("Message not found in loaded activity")
    assertEquals(0, consumed)
    draw()
    assertFalse(visited())
    compose.onNodeWithText("Dismiss").performClick()
    app.waitFor { consumed == 1 && !app.shows("Finding message…") }
    draw()
    app.waitFor { visited() }
    assertEquals(1, consumed)
  }

  @Test
  fun firstMessageOpensAboveTheEndAndIsConsumedOnce() {
    var consumed = 0
    openAt(ThreadAnchor.Message(MessageId("thread-2-um-1"))) { consumed++ }
    app.waitFor { consumed == 1 && !app.shows("Finding message…") }
    draw()
    app.waitFor { visited() }
    compose.onNodeWithText("Profile the cold start and tell me what dominates.").assertIsDisplayed()
    assertEquals(1, consumed)
  }

  @Test
  fun finishedRunRevealsItsCommandInsideTheFold() {
    var consumed = 0
    val id = ItemId("thread-2-command_execution-echo anchor")
    openAt(ThreadAnchor.Item(id), prepare = {
      app.world.work("thread-2")
      app.world.command("thread-2", "echo anchor", over = true)
      app.world.command("thread-2", "pwd", over = true)
      app.world.complete("thread-2")
    }) { consumed++ }
    app.waitFor { app.shows("echo anchor", substring = true) && consumed == 1 }
    assertFalse(app.shows("Finding message…"))
  }

  @Test
  fun consecutiveSearchOpensPreserveACompletedFoldAfterConsumption() = reopenFold(working = false)

  @Test
  fun aWorkingFoldClosedOnAnotherScreenOpensForTheHit() = reopenFold(working = true)

  private fun reopenFold(working: Boolean) {
    val ref = app.pair("Fix scroll jump")
    val thread = ref.threadId.value
    app.world.work(thread)
    app.world.command(thread, "echo anchor", over = true)
    app.world.command(thread, "pwd", over = true)
    if (!working) app.world.complete(thread)
    val resident = app.core.thread(ref)
    try {
      val kind = if (working) FoldKind.Working else FoldKind.Worked
      fun fold() = resident.model.value.rows.filterIsInstance<RunFoldRow>().lastOrNull { it.kind == kind }
      app.waitForCore { fold() != null }
      val foldKey = checkNotNull(fold()).key
      if (working) {
        resident.folds(setOf(foldKey))
        app.waitForCore { fold()?.open == false }
      }
      var generation by mutableIntStateOf(1)
      var consumed = 0
      var after: Set<String>? = null
      val core = object : T3Core by app.core {
        override fun thread(ref: ThreadRef): ThreadHandle {
          val delegate = app.core.thread(ref)
          return object : ThreadHandle by delegate {
            override fun folds(toggled: Set<String>) {
              delegate.folds(toggled)
              if (consumed == generation) after = toggled
            }
          }
        }
      }
      compose.setContent {
        key(generation) {
          val anchor = ThreadAnchor.Item(ItemId("thread-2-command_execution-echo anchor"))
          var route by remember { mutableStateOf(Route.Thread(generation.toString(), ref, anchor)) }
          FastThemeProvider(false) {
            ThreadScreen(core, remember { WarmHandles(core) }, route, remember { mutableIntStateOf(0) }, null,
              {}, {}, {}, {}, {}, onAnchorConsumed = { consumed++; route = route.copy(anchor = null) })
          }
        }
      }
      for (index in 1..2) {
        if (index == 2) compose.runOnIdle { after = null; generation++ }
        app.waitFor { app.shows("echo anchor", substring = true) && consumed == index && after != null }
        assertEquals(!working, foldKey in checkNotNull(after))
        app.waitFor { fold()?.open == true && app.shows("echo anchor", substring = true) }
        draw()
        assertFalse(app.shows("Finding message…"))
      }
    } finally {
      resident.close()
    }
  }

  @Test
  fun onlyDistinctBlockingRequestsOnEnabledComputersCountOldestFirst() {
    val ref = app.pair()
    val row = checkNotNull(app.core.threads.value.rowOf(ref))
    fun signal(id: String, time: Long, blocking: Boolean = true) = WaitingSignal(
      ref, PendingRequest(RuntimeRequestId(id), RequestKind.UserInput, Timestamp(time), blocking = blocking), Timestamp(time),
    )
    val first = signal("first", 10)
    val second = signal("second", 20)
    val optional = signal("optional", 5, blocking = false)
    val rows = listOf(
      row.copy(attention = Attention.Waiting(listOf(second, optional, first, second))),
      row.copy(attention = Attention.Result(null, Timestamp(30), failed = true)),
      row.copy(attention = Attention.Result(null, Timestamp(40), failed = false), unread = true),
    )
    val items = inboxItems(rows, setOf(ref.environmentId))
    assertEquals(2, items.badge)
    assertEquals(listOf(first, second), items.waiting.map { it.signal })
    assertEquals(optional, items.asked.single().signal)
    assertEquals(1, items.failed.size)
    assertEquals(1, items.finished.size)
    assertEquals(0, inboxItems(rows, emptySet()).badge)
    val settled = inboxItems(rows.map { it.copy(section = ThreadListSection.Settled) }, setOf(ref.environmentId))
    assertEquals(InboxItems(emptyList(), emptyList(), emptyList(), emptyList()), settled)
  }

  @Test
  fun aChildSignInOpensTheChildEvenWithAnOlderRuntimeQuestion() {
    val parent = app.pair("Fix scroll jump")
    val child = app.refOf("Keep drafts")
    val row = checkNotNull(app.core.threads.value.rowOf(parent))
    val link = PendingRequest(RuntimeRequestId("sign-in-item"), RequestKind.UserInput, Timestamp(10), userOnly = true)
    val signal = WaitingSignal(child, link, Timestamp.None, "Keep drafts")
    val opens = mutableListOf<ThreadRef>()
    compose.setContent {
      FastThemeProvider(false) {
        ProvideTicker(1000) {
          WaitingRequest(app.core, InboxRequest(row, signal), null, true, { opens += it }) {
            fail("A sign-in must never expand a runtime card")
          }
        }
      }
    }
    val label = "Keep drafts · Sign in or link account"
    compose.onNodeWithText(label).performClick()
    app.world.askOne(child.threadId.value, "earlier", "Earlier question")
    app.waitForCore { app.core.threads.value.badge == 1 }
    compose.onNodeWithText(label).performClick()
    assertEquals(listOf(child, child), opens)
    assertFalse(app.shows("Earlier question"))
    assertFalse(visited())
    assertTrue(app.committed().isEmpty())
  }

  @Test
  fun remoteResolutionNeverSubstitutesAnotherQuestionWhileTheShellLags() {
    val ref = app.pair("Fix scroll jump")
    app.world.askQuestions(ref.threadId.value, listOf("old" to "Earlier input", "new" to "Latest input"))
    app.waitForCore { app.core.threads.value.badge == 1 }
    val row = app.core.threads.value.waiting.single()
    val request = InboxRequest(row, (row.attention as Attention.Waiting).signals.single())
    var selected by mutableStateOf<Selected?>(null)
    compose.setContent {
      FastThemeProvider(false) {
        ProvideTicker(1000) {
          androidx.compose.foundation.layout.Column {
            WaitingRequest(app.core, request, selected, true, {}) { selected = it }
          }
        }
      }
    }
    compose.onNodeWithText("Question").performClick()
    app.waitFor("Latest input")
    assertFalse(app.shows("Earlier input"))
    tap("Previous request")
    app.waitFor("Earlier input")
    tap("Next request")
    app.waitFor("Latest input")
    app.world.resolve(ref.threadId.value, "new")
    app.waitFor { selected == null && !app.shows("Latest input") }
    assertFalse(app.shows("Earlier input"))
    compose.onNodeWithText("Question").performClick()
    app.waitFor { selected == null }
    draw()
    assertFalse(app.shows("Earlier input"))
    assertFalse(visited())
    assertTrue(app.committed().isEmpty())
  }

  @Test
  fun remountAfterSteppedQuestionResolvedRequiresAFreshTap() = remountSteppedQuestion(resolve = true)

  @Test
  fun remountWhileSteppedQuestionWaitsKeepsItSelected() = remountSteppedQuestion(resolve = false)

  private fun remountSteppedQuestion(resolve: Boolean) {
    val ref = app.pair("Fix scroll jump")
    app.world.askQuestions(ref.threadId.value, listOf("old" to "Earlier input", "new" to "Latest input"))
    app.waitForCore { app.core.threads.value.badge == 1 }
    val row = app.core.threads.value.waiting.single()
    val request = InboxRequest(row, (row.attention as Attention.Waiting).signals.single())
    var handles = 0
    val core = object : T3Core by app.core {
      override fun thread(ref: ThreadRef): ThreadHandle {
        val handle = app.core.thread(ref)
        handles++
        return object : ThreadHandle by handle {
          override fun close() {
            handles--
            handle.close()
          }
        }
      }
    }
    var mounted by mutableStateOf(true)
    var selected by mutableStateOf<Selected?>(null)
    compose.setContent {
      FastThemeProvider(false) {
        ProvideTicker(1000) {
          if (mounted) androidx.compose.foundation.layout.Column {
            WaitingRequest(core, request, selected, true, {}) { selected = it }
          }
        }
      }
    }
    compose.onNodeWithText("Question").performClick()
    app.waitFor("Latest input")
    tap("Previous request")
    app.waitFor("Earlier input")
    assertEquals(1, handles)
    compose.runOnIdle { mounted = false }
    compose.waitForIdle()
    assertEquals(0, handles)
    assertNotNull(selected)
    if (resolve) app.world.resolve(ref.threadId.value, "old")
    compose.runOnIdle { mounted = true }
    app.waitFor { selected == null || app.shows("Earlier input") || app.shows("Latest input") }
    assertFalse("The originating question must not replace the stepped question", app.shows("Latest input"))
    if (resolve) {
      app.waitFor { selected == null && handles == 0 }
      compose.onNodeWithText("Submit answers").assertDoesNotExist()
      compose.onNodeWithText("Question").performClick()
      app.waitFor("Latest input")
    } else {
      compose.onNodeWithText("Earlier input").assertExists()
    }
    draw()
    assertFalse(visited())
    assertTrue(app.committed().isEmpty())
  }

  private fun tap(label: String) = compose.onNodeWithContentDescription(label).performClick()

  @Test
  fun onePinnedChildRequestAcrossHomeAndInboxRespondsToRemoteDismissalWithoutAVisit() {
    val parent = app.pair("Fix scroll jump")
    val child = app.refOf("Keep drafts")
    app.world.elsewhere(parent.threadId.value, "thread.pin", "orderKey" to "n")
    app.world.nest(child.threadId.value, parent.threadId.value)
    app.world.ask(child.threadId.value, listOf("first" to "file-a", "second" to "file-b"))
    app.waitForCore { app.core.threads.value.badge == 1 }
    val list = app.core.threads.value
    val row = homeItems(list, emptySet(), 10).filterIsInstance<HomeItem.Thread>().single { it.row.ref == parent }.row
    assertTrue(row.pinned)
    val excluded = SearchScope(parent.environmentId, app.refOf("Retry failed sends").let { list.rowOf(it)!!.projectId })
    assertTrue(homeItems(list, emptySet(), 10, excluded).filterIsInstance<HomeItem.Thread>().none { it.row.ref == parent })
    var readers = 0
    val core = object : T3Core by app.core {
      override fun childRequests(parent: ThreadRef, child: AskingChild): ChildRequests? {
        val reader = app.core.childRequests(parent, child) ?: return null
        readers++
        return object : ChildRequests by reader {
          override fun close() {
            readers--
            reader.close()
          }
        }
      }
    }
    app.show(core = core, dark = true)
    app.waitFor("Fix scroll jump")
    assertFalse(app.shows("Needs you"))
    assertEquals(0, readers)
    tap("Inbox, 1 waiting")
    app.waitFor { compose.onAllNodesWithContentDescription("Inbox, 2 waiting").fetchSemanticsNodes().isNotEmpty() }
    assertEquals(1, readers)
    tap("Chats")
    app.waitFor("Fix scroll jump")
    assertFalse(app.shows("Needs you"))
    assertEquals(0, readers)
    tap("Inbox, 1 waiting")
    app.waitFor("Waiting on you")
    compose.onAllNodesWithText("Keep drafts · Approval")[0].performClick()
    app.waitFor { app.shows("of 2", substring = true) }
    app.world.elsewhere(child.threadId.value, "thread.metadata.update", "title" to "Renamed child")
    app.waitFor("Renamed child · Approval")
    assertTrue(app.shows("of 2", substring = true))
    draw()
    app.world.resolve(child.threadId.value, "second")
    app.world.resolve(child.threadId.value, "first")
    app.waitFor { app.core.threads.value.badge == 0 && !app.shows("Waiting on you") }
    tap("Chats")
    app.waitFor("Fix scroll jump")
    assertFalse(app.shows("Needs you"))
    assertTrue(synchronized(app.world) { app.world.ledger.committed.values.none { it.string("type") == "thread.visit" } })
  }

  private fun back() {
    compose.runOnUiThread { compose.activity.onBackPressedDispatcher.onBackPressed() }
    compose.waitForIdle()
  }

  @Test
  @Config(sdk = [34], qualifiers = "w360dp-h800dp-xhdpi", fontScale = 1.6f)
  fun backClosesTheExpandedQuestionThenTheAnswerClearsBothListsWithoutAVisit() {
    val ref = app.pair("Fix scroll jump")
    app.world.askOne(ref.threadId.value, "pick", "Pick a branch")
    app.waitForCore { app.core.threads.value.badge == 1 }
    app.show()
    app.waitFor("Fix scroll jump")
    assertFalse(app.shows("Needs you"))
    tap("Inbox, 1 waiting")
    app.waitFor("Question")
    compose.onNodeWithText("Question").assert(hasStateDescription("Collapsed")).performClick()
    app.waitFor("Pick a branch")
    compose.onNodeWithText("Question").assert(hasStateDescription("Expanded"))
    back()
    assertFalse(app.shows("Pick a branch"))
    compose.onNodeWithText("Question").performClick()
    app.waitFor("Pick a branch")
    compose.onNodeWithText("develop").performClick()
    compose.onNodeWithText("Submit answers").performClick()
    app.waitFor { app.core.threads.value.badge == 0 && !app.shows("Waiting on you") }
    back()
    app.waitFor("Chats")
    assertFalse(app.shows("Needs you"))
    assertNull(app.core.threads.value.rowOf(ref)?.attention)
    assertFalse(visited())
  }

  @Test
  fun filtersStayOnChatsWhileInboxMarksResultsAcrossProjects() {
    app.pair()
    app.show()
    app.waitFor("Fix scroll jump")
    tap("Filter chats")
    app.waitFor("Computer")
    compose.onNode(hasText("Android app · Fake host") and hasAnyAncestor(isDialog())).performClick()
    app.waitFor("Approval card layout")
    assertFalse(app.shows("Fix scroll jump"))
    tap("Inbox")
    app.waitFor("Fix scroll jump")
    compose.onNodeWithText("Mark all seen").performClick()
    app.waitFor("Nothing waiting on you")
    assertFalse(app.shows("Couldn’t confirm", substring = true))
    app.waitFor { synchronized(app.world) { app.world.ledger.committed.values.count { it.string("type") == "thread.visit" } == 2 } }
    back()
    app.waitFor("Approval card layout")
    assertFalse(app.shows("Fix scroll jump"))
    tap("Remove Android app filter")
    app.waitFor("Fix scroll jump")
    tap("Remove Fake host filter")
    compose.onNodeWithContentDescription("Remove Fake host filter").assertDoesNotExist()
  }

  @Test
  fun reopeningAFailedRowCannotResubmitAnInFlightSetupRetry() {
    val ref = app.pair("Fix scroll jump")
    app.world.failSetup(ref.threadId.value, "Cannot fetch base")
    app.host.onCall(CommandLedger.DISPATCH) { Reply.Silent }
    app.show()
    app.waitFor("Fix scroll jump")
    tap("Inbox")
    app.waitFor("Failed")
    val title = compose.onNodeWithText("Fix scroll jump")
    title.performClick()
    app.waitFor { compose.onAllNodes(hasText("Retry") and isEnabled()).fetchSemanticsNodes().isNotEmpty() }
    val retry = compose.onNodeWithText("Retry")
    retry.performClick()
    app.waitFor { app.host.requestsFor(CommandLedger.DISPATCH).any { it.payload.string("type") == "prepared-run.retry" } }
    title.performClick()
    retry.assertDoesNotExist()
    title.performClick()
    retry.assertIsNotEnabled().performTouchInput { click() }
    assertEquals(1, app.core.actions.value.actions.count { it.ref == ref && it.isUnderWay })
  }

  @Test
  fun retryNeverResendsAnEarlierMessageAndOnlyRestartsTheFailedSetup() {
    val ref = app.pair("Fix scroll jump")
    val thread = ref.threadId.value
    app.world.work(thread)
    app.world.fail(thread)
    app.waitForCore { (app.core.threads.value.rowOf(ref)?.attention as? Attention.Result)?.failed == true }
    val handle = app.core.thread(ref)
    try {
      app.waitForCore { handle.model.value.status == ThreadStatus.Current }
      app.show()
      app.waitFor("Fix scroll jump")
      tap("Inbox")
      app.waitFor("Failed")
      compose.onNodeWithText("Fix scroll jump").performClick()
      compose.onNodeWithText("Retry").assertIsNotEnabled()
      val run = app.world.failSetup(thread, "Cannot fetch base")
      app.waitFor { compose.onAllNodes(hasText("Retry") and isEnabled()).fetchSemanticsNodes().isNotEmpty() }
      compose.onNodeWithText("Retry").performClick()
      app.waitFor { "prepared-run.retry" in app.committed() }
      val sent = synchronized(app.world) { app.world.ledger.committed.values.toList() }
      assertEquals(run, sent.single { it.string("type") == "prepared-run.retry" }.string("runId"))
      assertTrue(sent.none { it.string("type") == "message.dispatch" })
    } finally {
      handle.close()
    }
  }

  private fun review(host: FakeHost, number: Int) {
    val entry = """"host":"github.com","projectId":"p","repository":"garden/mobile","number":$number,
      "title":"Review $number","state":"open","viewerReviewRequested":true,"url":"https://github.com/garden/mobile/pull/$number",
      "author":{"login":"alex"},"headBranch":"search","baseBranch":"main""""
    host.onCall("pullRequests.list") {
      Reply.Success(Json.parseToJsonElement("""{"entries":[{$entry}],"viewers":{},"providers":[],"errors":[],"truncated":false,"nextCursors":{}}"""))
    }
    host.onCall("pullRequests.detail") {
      Reply.Success(Json.parseToJsonElement("""{$entry,"body":"Changes $number","headSha":"head","checks":[],
        "capabilities":{"review":{"verdicts":["request-changes"]}},"viewerPermissions":{"verdicts":["request-changes"]}}"""))
    }
  }

  @Test
  fun inboxPullOnVisibleComputerPreservesReviewOnHiddenComputer() {
    val computers = PairedProjects()
    try {
      computers.desk.scopes += " source-control:write"
      review(computers.local, 12)
      review(computers.remote, 13)
      val core = computers.start(compose.activity.filesDir)
      compose.activity.getSharedPreferences("home", 0).edit().putString("hidden", """["${computers.desk.environment}"]""").apply()
      app.show(core = core)
      app.waitFor("Fix scroll jump")
      tap("PRs")
      app.waitFor("Review 12")
      compose.onNodeWithText("Review 12").performClick()
      app.waitFor("Review")
      compose.onNodeWithText("Review").performClick()
      compose.onNodeWithContentDescription("Message").performTextInput("Please cover this case")
      compose.onNodeWithContentDescription("Inbox", useUnmergedTree = true).performSemanticsAction(SemanticsActions.OnClick)
      app.waitFor("Review 13")
      compose.onNodeWithText("Review 12").assertDoesNotExist()
      compose.onNodeWithText("Review 13").performClick()
      app.waitFor("Changes 13")
      back()
      app.waitFor("Review 13")
      tap("PRs")
      app.waitFor("garden/mobile #12")
      compose.onNodeWithContentDescription("Message").assertTextContains("Please cover this case")
    } finally {
      computers.close()
    }
  }

  @Test
  fun hiddenComputerKeepsItsReviewDraftAndPendingWriteWhenInboxOpens() {
    app.world.scopes += " source-control:write"
    review(app.host, 12)
    app.host.onCall("pullRequests.submitReview") { Reply.Silent }
    val host = app.pair().environmentId
    compose.activity.getSharedPreferences("home", 0).edit().putString("hidden", """["${host.value}"]""").apply()
    app.show()
    val store = compose.runOnIdle {
      ViewModelProvider(compose.activity)[PullsModel::class.java].store(app.core, null).apply { open() }
    }
    app.waitFor { compose.runOnIdle { store.state.value.sources.isNotEmpty() } }
    val ref = store.state.value.sources.single().page.entries.single().ref
    compose.runOnIdle { store.select(ref) }
    app.waitFor { compose.runOnIdle { store.state.value.selected?.access?.verdicts?.contains(Verdict.RequestChanges) == true } }
    val review = PullWrite.Review(Verdict.RequestChanges, "head")
    val body = "Please cover this case"
    compose.runOnIdle {
      store.compose(review)
      store.edit(body)
      store.write(ref, review, body)
    }
    app.waitFor { app.host.requestsFor("pullRequests.submitReview").isNotEmpty() }
    compose.runOnIdle { store.exit() }
    tap("Inbox")
    app.waitFor("No saved activity")
    compose.onNodeWithText("Changes 12").assertDoesNotExist()
    back()
    compose.onNodeWithContentDescription("Chats").assertIsSelected()
    val selected = checkNotNull(store.state.value.selected)
    assertEquals(ref, selected.ref)
    assertEquals(review, selected.draft)
    assertEquals(body, selected.body)
    assertTrue(selected.writing)
  }

  @Test
  fun backClosesInboxPullDetailAndRetappingThePullsTabResetsItsList() {
    val reviews = (1..15).joinToString(",") { number ->
      """{"host":"github.com","projectId":"p","repository":"garden/mobile","number":$number,
        "title":"Review $number","state":"open","viewerReviewRequested":true,"checksState":"passing",
        "url":"https://github.com/garden/mobile/pull/$number","author":{"login":"alex"},"headBranch":"search","baseBranch":"main"}"""
    }
    app.host.onCall("pullRequests.list") {
      Reply.Success(Json.parseToJsonElement("""{"entries":[$reviews],"viewers":{},"providers":[],"errors":[],"truncated":false,"nextCursors":{}}"""))
    }
    app.host.onCall("pullRequests.detail") { Reply.Silent }
    app.pair()
    app.show()
    app.waitFor("Fix scroll jump")
    tap("Inbox")
    app.waitFor("Review 1")
    compose.onNodeWithText("Review 1").performClick()
    app.waitFor("Loading overview…")
    back()
    app.waitFor("Review 1")
    compose.onNodeWithContentDescription("Inbox").assertIsSelected()
    back()
    compose.onNodeWithContentDescription("Chats").assertIsSelected()
    tap("PRs")
    app.waitFor("Review 1")
    val list = compose.onNode(hasScrollToIndexAction()).performScrollToIndex(12)
    compose.onNodeWithText("Review 1").assertDoesNotExist()
    val axis = list.fetchSemanticsNode().config[SemanticsProperties.VerticalScrollAxisRange]
    val start = axis.value()
    compose.mainClock.autoAdvance = false
    tap("PRs")
    compose.mainClock.advanceTimeUntil { axis.value() < start }
    assertTrue(axis.value() > 0f)
    compose.mainClock.autoAdvance = true
    app.waitFor("Review 1")
    assertEquals(0f, axis.value())
    compose.onNodeWithContentDescription("PRs").assertIsSelected()
  }

  @Test
  fun threadBackRestoresInboxAndSearchRemainsInChats() {
    app.pair()
    app.show()
    app.waitFor("Fix scroll jump")
    tap("Inbox")
    app.waitFor("Finished")
    compose.onNodeWithText("Fix scroll jump").performClick()
    compose.onNodeWithText("Open thread").performClick()
    app.waitFor { compose.onAllNodesWithContentDescription("Thread actions").fetchSemanticsNodes().isNotEmpty() }
    tap("Back")
    app.waitFor("Finished")
    tap("Chats")
    tap("Search chats")
    compose.onNode(hasSetTextAction()).performTextInput("scróll fix")
    app.waitFor("Fix scroll jump")
    compose.onNodeWithContentDescription("Inbox").assertDoesNotExist()
    compose.onNodeWithText("Fix scroll jump").performClick()
    app.waitFor { compose.onAllNodesWithContentDescription("Thread actions").fetchSemanticsNodes().isNotEmpty() }
    tap("Back")
    app.waitFor("Fix scroll jump")
    tap("Clear search")
    app.waitFor("Recent searches")
    compose.onNodeWithText("Clear").performClick()
    tap("Close search")
    compose.onNodeWithContentDescription("Inbox").assertExists()
  }
}
