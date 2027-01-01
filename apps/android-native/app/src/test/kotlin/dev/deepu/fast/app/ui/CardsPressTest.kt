package dev.deepu.fast.app.ui

import android.database.sqlite.SQLiteDatabase
import androidx.activity.ComponentActivity
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsNotSelected
import androidx.compose.ui.test.hasAnyDescendant
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasScrollAction
import androidx.compose.ui.test.hasScrollToNodeAction
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isEnabled
import androidx.compose.ui.test.junit4.StateRestorationTester
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onLast
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.unit.Density
import androidx.sqlite.SQLiteConnection
import androidx.sqlite.SQLiteDriver
import androidx.sqlite.SQLiteStatement
import androidx.sqlite.driver.AndroidSQLiteDriver
import dev.deepu.fast.app.corePlatform
import dev.deepu.fast.app.coreScope
import dev.deepu.fast.app.fakeSocketThread
import dev.deepu.fast.app.nav.Route
import dev.deepu.fast.app.nav.WarmHandles
import dev.deepu.fast.app.newthread.NewThreadScreen
import dev.deepu.fast.app.pairNow
import dev.deepu.fast.app.startInFront
import dev.deepu.fast.app.theme.FastThemeProvider
import dev.deepu.fast.app.thread.ThreadScreen
import dev.deepu.fast.core.EnvironmentId
import dev.deepu.fast.core.RunId
import dev.deepu.fast.core.ThreadId
import dev.deepu.fast.core.ThreadRef
import dev.deepu.fast.core.attach.HeldImages
import dev.deepu.fast.core.attach.ImageSource
import dev.deepu.fast.core.attach.LocalImage
import dev.deepu.fast.core.attach.PreparedImage
import dev.deepu.fast.core.attach.StoredRead
import dev.deepu.fast.core.fakehost.FakeHost
import dev.deepu.fast.core.fakehost.FakeWorld
import dev.deepu.fast.core.fakehost.InMemoryVault
import dev.deepu.fast.core.net.string
import dev.deepu.fast.core.present.ApprovalCard
import dev.deepu.fast.core.present.AssistantMessageRow
import dev.deepu.fast.core.present.ThreadModel
import dev.deepu.fast.core.present.ThreadStatus
import dev.deepu.fast.core.runtime.T3Core
import dev.deepu.fast.core.runtime.ThreadAction
import dev.deepu.fast.core.runtime.ThreadHandle
import java.io.File
import java.time.Instant
import java.util.concurrent.CountDownLatch
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.job
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import org.junit.After
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class CardsPressTest {
  @OptIn(ExperimentalTestApi::class)
  @get:Rule val compose = createAndroidComposeRule<ComponentActivity>(StandardTestDispatcher())

  private val scope = coreScope()
  private val socketThread = fakeSocketThread()
  private val host = FakeHost(socketThread).apply { keepsFrames = false }
  private val tokens = Channel<Unit>(Channel.UNLIMITED)
  private val world = FakeWorld(host, socketThread, pace = { tokens.receive() })
  private val ref = ThreadRef(EnvironmentId(world.environment), ThreadId(THREAD))
  private lateinit var core: ScreenCore
  private val counts = CompositionCounts()
  private val fontScale = mutableFloatStateOf(1f)
  private val restoration = StateRestorationTester(compose)
  private var away = false
  private var newThread = false
  private var draft = ""
  private val store = GatedStore()
  private val vault = InMemoryVault()
  private var process: Job? = null
  private val returns = mutableIntStateOf(0)
  private val openedThreads = ArrayList<ThreadRef>()

  private val screen: ThreadHandle
    get() = core.opened

  @Before
  fun open() {
    core = pairedCore("cards-press")
    restoration.setContent {
      returns.intValue
      if (away) return@setContent
      val shownOn = core
      FastThemeProvider {
        CompositionLocalProvider(LocalCompositionCountsForTests provides counts, LocalDensity provides Density(LocalDensity.current.density, fontScale.floatValue)) {
          if (newThread) NewThreadScreen(shownOn, Route.NewThread("2", draft, full = true), { away }, null, {}, {}, {}, { away = true })
          else ThreadScreen(shownOn, WarmHandles(shownOn), Route.Thread("1", ref), mutableIntStateOf(0), null, {}, {}, {}, { openedThreads += it }, {})
        }
      }
    }
  }

  private fun pairedCore(name: String): ScreenCore {
    File(compose.activity.filesDir, name).deleteRecursively()
    val core = startedCore(name)
    core.pairNow(world)
    return core
  }

  private fun startedCore(name: String): ScreenCore {
    val job = Job(scope.coroutineContext[Job]).also { process = it }
    val core = ScreenCore(T3Core(corePlatform(File(compose.activity.filesDir, name), vault, host, host, CoroutineScope(scope.coroutineContext + job), { "test" }, nowMs = ::realMs, elapsedMs = ::realMs, driver = store)))
    core.startInFront()
    return core
  }

  /** The device's own database, whose reads of a composer's images can be held. */
  private class GatedStore(private val real: SQLiteDriver = AndroidSQLiteDriver()) : SQLiteDriver {
    @Volatile var held: CountDownLatch? = null

    override fun open(fileName: String): SQLiteConnection {
      val connection = real.open(fileName)
      return object : SQLiteConnection by connection {
        override fun prepare(sql: String): SQLiteStatement {
          val statement = connection.prepare(sql)
          return object : SQLiteStatement by statement {
            override fun step(): Boolean {
              if (sql.startsWith("SELECT") && "FROM images WHERE kind = ?" in sql) held?.await()
              return statement.step()
            }
          }
        }
      }
    }
  }

  /** New thread on a process that just started, whose stored draft is [text] and maybe a photo, with the read of its images held until [read]. */
  private fun coldNewThread(text: String, photo: Boolean) {
    leaveTheScreen()
    core.newThread().apply {
      this@CardsPressTest.draft = draft
      edit(text)
      if (photo) runBlocking { withTimeout(WAIT_MS) { check(attach(listOf(ImageSource { PreparedImage("photo", "thumb", "old.png", "image/png", 10, 4, 4) })).await().added == 1) } }
      runBlocking { withTimeout(WAIT_MS) { model.first { it.canStart && it.images.isNotEmpty() == photo } } }
      close()
    }
    compose.waitUntil(WAIT_MS) { storedText(draft) == text }
    runBlocking { process!!.cancelAndJoin() }
    store.held = CountDownLatch(1)
    core = startedCore("cards-press")
    newThread = true
    showTheScreen()
    awaitNode(hasContentDescription("Start") and isEnabled())
  }

  private fun storedText(draft: String): String? =
    SQLiteDatabase.openDatabase(File(compose.activity.filesDir, "cards-press/user.db").path, null, SQLiteDatabase.OPEN_READONLY).use { db ->
      db.rawQuery("SELECT text FROM launch_drafts WHERE id = ?", arrayOf(draft)).use { if (it.moveToFirst()) it.getString(0) else null }
    }

  private fun read() {
    store.held!!.countDown()
    store.held = null
  }

  private fun launches(): Int = synchronized(world) { world.launched.size }

  private class ScreenCore(private val core: T3Core) : T3Core by core {
    lateinit var opened: ThreadHandle
    var lateDrafts = false
    var lateImages = false

    override fun thread(ref: ThreadRef): ThreadHandle =
      core.thread(ref).let {
        when {
          lateDrafts -> LateDraft(it)
          lateImages -> LateImages(it)
          else -> it
        }
      }.also { opened = it }
  }

  private class LateImages(inner: ThreadHandle) : ThreadHandle by inner {
    override val images = MutableStateFlow(HeldImages.LOADING)
  }

  private class LateDraft(private val inner: ThreadHandle) : ThreadHandle by inner {
    private val wakes = MutableStateFlow(0)
    private var late: String? = null

    override val unclaimed: StateFlow<Int> = wakes

    var handedOut: String? = null
      private set

    override fun claim(field: String): String? = late?.let { "$it\n\n$field" }?.also { late = null; handedOut = it }

    fun arrive(text: String) {
      late = text
      wakes.value++
    }
  }

  @After
  fun close() = runBlocking {
    store.held?.countDown()
    withTimeout(WAIT_MS) {
      scope.coroutineContext.job.cancelAndJoin()
      socketThread.coroutineContext.job.cancelAndJoin()
    }
  }

  @Test
  fun aPressHeldWhileTheCardChangesAnswersNothing() {
    onHost { world.ask(THREAD, listOf("req-1" to "Run ls?")) }
    awaitNode(hasText("Run ls?"))
    press(hasText("Allow once"))
    onHost { world.ask(THREAD, listOf("req-1" to "Run rm -rf build?")) }
    awaitNode(hasText("Run rm -rf build?"))
    release()

    compose.onNode(hasText("Allow once")).performClick()
    awaitSent(RESPOND)
    assertEquals(1, count(RESPOND), "the released press sent nothing ahead of the fresh tap")
  }

  @Test
  fun aPressHeldWhileTheRunChangesStopsNothing() {
    compose.onNode(hasSetTextAction()).performTextInput("Go")
    compose.onNode(hasContentDescription("Send")).performClick()
    awaitNode(hasContentDescription("Stop"))
    press(hasContentDescription("Stop"))
    onHost { world.ask(THREAD, emptyList()) }
    runBlocking { withTimeout(WAIT_MS) { screen.model.first { it.stop?.run == RunId("$THREAD-run-7") } } }
    compose.waitForIdle()
    release()

    compose.onNode(hasContentDescription("Stop")).performClick()
    awaitSent(INTERRUPT)
    assertEquals(1, count(INTERRUPT), "the released press stopped nothing ahead of the fresh tap")
  }

  @Test
  fun stopIsOfferedOnlyOnceTheThreadIsCurrentAndTheRunStillGoes() {
    onHost { world.ask(THREAD, emptyList()) }
    for (finishes in listOf(false, true)) {
      awaitNode(hasContentDescription("Stop"))
      onHost {
        world.holdThreads()
        host.killAll()
      }
      runBlocking { withTimeout(WAIT_MS) { screen.model.first { it.status == ThreadStatus.Syncing && it.stop != null } } }
      compose.waitForIdle()
      compose.onNode(hasContentDescription("Stop")).assertDoesNotExist()
      if (finishes) onHost { world.complete(THREAD) }
      onHost { world.answerThreads() }
      runBlocking { withTimeout(WAIT_MS) { screen.model.first { it.status == ThreadStatus.Current } } }
      compose.waitForIdle()
      if (finishes) compose.onNode(hasContentDescription("Stop")).assertDoesNotExist() else compose.onNode(hasContentDescription("Stop")).assertExists()
    }
  }

  @Test
  fun aSendHeldWhileOlderTextArrivesInTheFieldSendsNothing() {
    core.lateDrafts = true
    reopenTheScreen()
    compose.onNode(hasSetTextAction()).performTextInput("mine")
    press(hasContentDescription("Send"))
    compose.runOnIdle { (screen as LateDraft).arrive("older") }
    compose.waitForIdle()
    compose.onNode(hasSetTextAction()).assert(hasText("older\n\nmine"))
    release()
    compose.onNode(hasSetTextAction()).assert(hasText("older\n\nmine"))

    compose.onNode(hasContentDescription("Send")).performClick()
    compose.waitUntil(WAIT_MS) { texts().isNotEmpty() }
    assertEquals(listOf<String?>("older\n\nmine"), texts())
  }

  @Test
  fun aSendLiftedBeforeAnyFrameShowedOlderTextSendsNothing() {
    core.lateDrafts = true
    reopenTheScreen()
    compose.onNode(hasSetTextAction()).performTextInput("mine")
    press(hasContentDescription("Send"))
    val composed = counts["Composer"]
    val late = screen as LateDraft
    compose.mainClock.autoAdvance = false
    compose.runOnUiThread { late.arrive("older") }
    compose.mainClock.advanceTimeBy(1, ignoreFrameDuration = true)
    assertEquals("older\n\nmine", late.handedOut, "the claim put older text in the field")
    assertEquals(composed, counts["Composer"], "no frame has shown it yet")
    compose.onRoot().performTouchInput { up() }
    compose.mainClock.autoAdvance = true
    compose.waitForIdle()
    compose.onNode(hasSetTextAction()).assert(hasText("older\n\nmine"))

    compose.onNode(hasContentDescription("Send")).performClick()
    compose.waitUntil(WAIT_MS) { texts().isNotEmpty() }
    assertEquals(listOf<String?>("older\n\nmine"), texts())
  }

  @Test
  fun feedbackWaitingForImagesCannotFollowTheSelectionToAnotherApproval() {
    core.lateImages = true
    reopenTheScreen()
    onHost { world.ask(THREAD, listOf("rq-build" to "Build?", "rq-publish" to "Publish?"), feedback = true) }
    awaitNode(hasText("1 of 2"))
    compose.onNode(hasSetTextAction()).performTextInput("Use the clean task")
    compose.onNode(hasContentDescription("Decline and send")).performClick()
    compose.onNode(hasContentDescription("Next request")).performClick()
    awaitNode(hasText("The approval changed. Nothing was sent."))
    showImages(HeldImages.NONE)
    compose.waitForIdle()
    compose.onNode(hasSetTextAction()).assert(hasText("Use the clean task"))
    assertEquals(emptyList(), responses())
    assertEquals(emptyList(), texts())
  }

  @Test
  fun aSendTappedWhileTheDraftsImagesAreReadGoesOnceWhenThereAreNone() {
    core.lateImages = true
    reopenTheScreen()
    compose.onNode(hasSetTextAction()).performTextInput("only words")
    repeat(2) { compose.onNode(hasContentDescription("Send")).performClick() }
    compose.waitForIdle()
    assertEquals(emptyList(), texts())
    showImages(HeldImages.NONE)
    compose.waitUntil(WAIT_MS) { texts().isNotEmpty() }
    compose.onNode(hasSetTextAction()).assert(hasText(""))
    compose.waitForIdle()
    assertEquals(listOf<String?>("only words"), texts())
  }

  @Test
  fun aSendTappedWhileTheDraftsImagesAreReadSendsNothingWhenThereIsOneTheTextChangedOrTheScreenClosed() {
    core.lateImages = true
    reopenTheScreen()
    val photo = LocalImage("local-1", "old.png", "image/png", 10, 4, 4, "photo", "thumb")
    compose.onNode(hasSetTextAction()).performTextInput("words")
    compose.onNode(hasContentDescription("Send")).performClick()
    showImages(HeldImages(listOf(photo), 0))
    awaitNode(hasText("This draft has images you had not seen yet", substring = true))
    compose.onNode(hasContentDescription("Remove old.png")).assertExists()

    showImages(HeldImages.LOADING)
    compose.onNode(hasContentDescription("Send")).performClick()
    compose.onNode(hasSetTextAction()).performTextInput(" and more ")
    showImages(HeldImages.NONE)
    awaitNode(hasText("changed just before it was sent", substring = true))

    showImages(HeldImages.LOADING)
    compose.onNode(hasContentDescription("Send")).performClick()
    showImages(HeldImages(emptyList(), 0, StoredRead.Failed))
    awaitNode(hasText("could not be read, so nothing was sent", substring = true))

    showImages(HeldImages.LOADING)
    compose.onNode(hasContentDescription("Send")).performClick()
    val left = screen as LateImages
    leaveTheScreen()
    left.images.value = HeldImages.NONE
    showTheScreen()
    showImages(HeldImages.NONE)
    compose.waitForIdle()
    assertEquals(emptyList(), texts())
  }

  @Test
  fun aTapWhileTheDraftsImagesAreStillReadSendsOnceAndNeverStopsTheRunningAgent() {
    onHost { world.ask(THREAD, emptyList()) }
    awaitNode(hasContentDescription("Stop"))
    core.lateImages = true
    reopenTheScreen()
    compose.onNode(hasSetTextAction()).performTextInput("only words")
    awaitNode(hasContentDescription("Send to the agent now"))
    compose.onNode(hasContentDescription("Send to the agent now")).performClick()
    showImages(HeldImages.NONE)
    compose.waitUntil(WAIT_MS) { texts().isNotEmpty() }
    compose.waitForIdle()
    assertEquals(listOf<String?>("only words"), texts())
    assertFalse(sent(INTERRUPT))
  }

  @Test
  fun startTappedTwiceOnAColdStartWithOnlyWordsMakesOneThread() {
    coldNewThread("only words", photo = false)
    repeat(2) { compose.onNode(hasContentDescription("Start")).performClick() }
    compose.waitForIdle()
    assertEquals(0, launches())
    read()
    compose.waitUntil(WAIT_MS) { launches() > 0 }
    compose.waitForIdle()
    assertEquals(1, launches())
  }

  @Test
  fun startTappedOnAColdStartWithAPhotoShowsItAndStartsNothing() {
    coldNewThread("words", photo = true)
    compose.onNode(hasContentDescription("Start")).performClick()
    read()
    awaitNode(hasText("This draft has attachments you had not seen yet", substring = true))
    compose.onNode(hasContentDescription("Remove old.png")).assertExists()
    assertEquals(0, launches())
  }

  @Test
  fun startTappedOnAColdStartIsDroppedWhenTheScreenCloses() {
    coldNewThread("only words", photo = false)
    compose.onNode(hasContentDescription("Start")).performClick()
    leaveTheScreen()
    read()
    showTheScreen()
    runBlocking { withTimeout(WAIT_MS) { core.newThread(draft).model.first { it.canStart } } }
    compose.waitForIdle()
    compose.onNode(hasSetTextAction()).assert(hasText("only words"))
    assertEquals(0, launches())
  }

  private fun showImages(held: HeldImages) = compose.runOnIdle { (screen as LateImages).images.value = held }

  @Test
  fun typingRecomposesNeitherTheComposerNorTheSendButton() {
    runBlocking { withTimeout(WAIT_MS) { screen.model.first { it.rows.isNotEmpty() } } }
    awaitSettled()
    runBlocking { withTimeout(WAIT_MS) { screen.images.first { it.stored == StoredRead.Done } } }
    compose.onNode(hasSetTextAction()).performTextInput("a")
    compose.waitForIdle()
    val before = counts["Composer"] to counts["SendButton"]
    compose.onNode(hasSetTextAction()).performTextInput("b")
    compose.onNode(hasSetTextAction()).performTextInput("c")
    compose.waitForIdle()
    assertEquals(before, counts["Composer"] to counts["SendButton"], "keystrokes reached only the field")
  }

  @Test
  fun typingOverARunOrInAQueuedMessageReachesOnlyTheField() {
    onHost {
      world.work(THREAD)
      world.queue(THREAD, listOf("Later"), paused = false)
    }
    awaitNode(hasText("Later"))
    awaitNode(hasContentDescription("Stop"))
    val parts = listOf("BottomPanels", "RunCapsule", "Composer", "SendButton")
    val box = compose.onNode(hasTestTag(TEXT_BOX))
    fun typesFreely(what: String) {
      box.performTextInput("a")
      compose.waitForIdle()
      val before = parts.map { counts[it] }
      repeat(5) { box.performTextInput("b") }
      compose.waitForIdle()
      assertEquals(before, parts.map { counts[it] }, what)
    }
    typesFreely("the message being written")
    compose.onNode(hasText("Later")).performClick()
    awaitNode(hasText("Editing a queued message"))
    typesFreely("the queued message being edited")
  }

  @Test
  fun aStopHeldWhileTheFieldFillsIsStillTheStopAndSendsNothing() {
    onHost { world.ask(THREAD, emptyList()) }
    awaitNode(hasContentDescription("Stop"))
    press(hasContentDescription("Stop"))
    compose.onNode(hasSetTextAction()).performTextInput("private note")
    compose.waitForIdle()
    release()
    awaitSent(INTERRUPT)
    compose.onNode(hasSetTextAction()).assert(hasText("private note"))
    assertEquals(emptyList(), texts())
  }

  @Test
  fun everyCardIsReachableAndTheSelectionStaysWhenAnotherCardLeaves() {
    onHost { world.ask(THREAD, listOf("rq-waiting" to null, "rq-blank" to " ", "rq-deploy" to "Deploy to staging?")) }
    awaitNode(hasText("3 of 3"))
    compose.onNode(hasText("Allow once")).assertExists()

    compose.onNode(hasContentDescription("Previous request")).performClick()
    awaitNode(hasText("2 of 3"))
    compose.onNode(hasContentDescription("Previous request")).performClick()
    awaitNode(hasText("1 of 3"))
    compose.onNode(hasText("Waiting for the host to send this request")).assertExists()
    compose.onNode(hasContentDescription("Next request")).performClick()
    awaitNode(hasText("2 of 3"))

    onHost { world.resolve(THREAD, "rq-waiting") }
    awaitNode(hasText("1 of 2"))
    compose.onNode(hasText("Allow once")).assertDoesNotExist()

    compose.onNode(hasContentDescription("Next request")).performClick()
    awaitNode(hasText("2 of 2"))
    compose.onNode(hasText("Allow once")).performClick()
    awaitSent(RESPOND)
    assertEquals(listOf<String?>("rq-deploy"), synchronized(world) { world.ledger.committed.values.filter { it.string("type") == RESPOND }.map { it.string("requestId") } })
  }

  @Test
  fun aSubagentsApprovalIsAnsweredFromItsParentAgainstTheSubagentsOwnRequest() {
    onHost {
      world.nest(CHILD, THREAD)
      world.ask(CHILD, listOf("rq-old" to "Run ls?"))
    }
    awaitNode(hasText("Run ls?"))
    onHost {
      world.resolve(CHILD, "rq-old")
      world.ask(CHILD, listOf("rq-new" to "Deploy to staging?"))
    }
    awaitNode(hasText("Deploy to staging?"))
    compose.onNode(hasText("Run ls?")).assertDoesNotExist()
    awaitNode(hasText("Allow once"))
    compose.onNode(hasText("Allow once")).performClick()
    awaitSent(RESPOND)
    assertEquals(listOf<Pair<String?, String?>>(CHILD to "rq-new"), responses().map { it.string("threadId") to it.string("requestId") })
    compose.waitUntil(WAIT_MS) { compose.onAllNodes(hasText("Allow once")).fetchSemanticsNodes().isEmpty() }
  }

  @Test
  fun aSubagentsApprovalIsAnsweredWhileAReplyIsOpenInTheReader() {
    val message = SemanticsMatcher.keyIsDefined(SemanticsActions.OnLongClick) and !hasSetTextAction()
    awaitNode(message)
    compose.onAllNodes(message).onLast().performSemanticsAction(SemanticsActions.OnLongClick)
    compose.onNode(hasText("Select text")).performClick()
    awaitNode(hasContentDescription("Copy all"))
    onHost {
      world.nest(CHILD, THREAD)
      world.ask(CHILD, listOf("rq-child" to "Deploy to staging?"))
    }
    awaitNode(hasText("Allow once"))
    compose.onNode(hasText("Allow once")).performClick()
    awaitSent(RESPOND)
    assertEquals(listOf<Pair<String?, String?>>(CHILD to "rq-child"), responses().map { it.string("threadId") to it.string("requestId") })
    compose.onNode(hasContentDescription("Copy all")).assertIsDisplayed()
  }

  @Test
  fun everyCardSaysWhoseItIsWhenSubagentsAskToo() {
    onHost {
      world.nest(CHILD, THREAD)
      world.ask(CHILD, listOf("rq-later" to "Run ls?"))
    }
    awaitNode(hasText("Approval from $CHILD_TITLE"))
    onHost {
      world.nest(EARLIER_CHILD, THREAD)
      world.ask(EARLIER_CHILD, listOf("rq-earlier" to "Run ls?"))
    }
    awaitNode(hasText(EARLIER_CHILD_TITLE, substring = true))
    compose.onNode(hasText("Approval from $CHILD_TITLE")).assertExists()

    onHost { world.ask(THREAD, listOf("rq-own" to "Run ls?")) }
    awaitNode(hasText("From this thread"))
    awaitNode(hasText("Allow once"))
    compose.onNode(hasText("Approval from", substring = true)).assertDoesNotExist()
    compose.onNode(hasText("Allow once")).assertIsDisplayed().performClick()
    awaitSent(RESPOND)
    onHost { world.resolve(THREAD, "rq-own") }

    awaitNode(hasText("Approval from $CHILD_TITLE"))
    awaitNode(hasText("Allow once"))
    compose.onNode(hasText("Allow once")).assertIsDisplayed().performClick()
    compose.waitUntil(WAIT_MS) { count(RESPOND) == 2 }
    assertEquals(listOf<String?>("rq-own", "rq-later"), responses().map { it.string("requestId") })
  }

  @Test
  fun aDeclineAnotherDeviceBeatSaysSoInTheParentUntilDismissed() {
    onHost {
      world.nest(CHILD, THREAD)
      world.ask(CHILD, listOf("rq-raced" to "Run ls?"))
    }
    awaitNode(hasText("Decline"))
    onHost { world.resolveUnseen("rq-raced") }
    compose.onNode(hasText("Decline")).assertIsDisplayed().performClick()

    val outcome = hasText("$CHILD_TITLE · Decision: Decline", substring = true)
    awaitNode(outcome)
    compose.waitUntil(WAIT_MS) { compose.onAllNodes(hasText("Allow once")).fetchSemanticsNodes().isEmpty() }
    awaitNode(hasText("Discard"))
    reopenTheScreen()
    compose.onNode(outcome).assertExists()
    awaitNode(hasText("Discard"))
    compose.onNode(hasText("Discard")).performScrollTo().performClick()
    compose.waitForIdle()
    compose.onNode(outcome).assertDoesNotExist()
  }

  @Test
  fun anAnswerInAChildThatCanNoLongerBeReadCanBeDismissedFromTheParent() {
    onHost {
      world.nest(CHILD, THREAD)
      world.ask(CHILD, listOf("rq-lost" to "Run ls?"))
    }
    awaitNode(hasText("Allow once"))
    onHost { world.revokeRead(CHILD) }
    host.onClientWrite = { if (RESPOND in it) host.killAll() }
    compose.onNode(hasText("Allow once")).assertIsDisplayed().performClick()
    val line = hasText("$CHILD_TITLE · Decision: Allow", substring = true)
    awaitNode(line)
    compose.onNode(hasText("Dismiss")).performScrollTo().performClick()
    compose.waitForIdle()
    compose.onNode(line).assertDoesNotExist()
  }

  @Test
  fun aRequestReplacedUnderTheTapSaysTheTapDidNotCount() {
    onHost {
      world.nest(CHILD, THREAD)
      world.ask(CHILD, listOf("rq-swapped" to "Run ls?"))
    }
    awaitNode(hasText("Decline"))
    val tap = compose.onNode(hasText("Decline")).fetchSemanticsNode().config[SemanticsActions.OnClick].action!!
    onHost { world.ask(CHILD, listOf("rq-swapped" to "Run rm -rf build?")) }
    awaitNode(hasText("Run rm -rf build?"))
    compose.runOnUiThread { tap() }

    awaitNode(hasText("$CHILD_TITLE · Decision: Decline", substring = true))
    compose.onNode(hasText("Run rm -rf build?")).assertExists()
    assertFalse(sent(RESPOND))
  }

  @Test
  fun aQueuedMessageNamesWhoWroteItAndShowsTheirOwnWords() {
    onHost {
      world.ask(THREAD, listOf("rq-busy" to "Run ls?"))
      world.queue(THREAD, listOf("Message from guest Sam, sent by the owner:\n\nPlease add tests"), paused = false, author("""{"context": {"version": 1, "records": [], "guest": {"name": "Sam", "text": "Please add tests", "guestMessageId": "gm-1", "shareId": "s-1"}}}"""))
      world.queue(THREAD, listOf("Rebase first"), paused = false, author("""{"createdBy": "agent", "creationSource": "mcp", "senderThreadId": "$CHILD"}"""))
    }
    fun assertNamed() {
      awaitNode(hasText("Guest: Sam"))
      compose.onNode(hasText("Please add tests")).assertExists()
      compose.onNode(hasText("Message from guest", substring = true)).assertDoesNotExist()
      compose.onNode(hasText("From $CHILD_TITLE")).assertExists()
    }
    assertNamed()
    restoreOnAFreshCore()
    assertNamed()
  }

  @Test
  fun aSubagentsApprovalSaysItWaitsForTheConnectionWhileOffline() {
    onHost {
      world.nest(CHILD, THREAD)
      world.ask(CHILD, listOf("rq-offline" to "Run ls?"))
    }
    awaitNode(hasText("Allow once"))
    onHost {
      host.refuseUpgrades = UNAVAILABLE
      host.killAll()
    }
    awaitNode(hasText("Offline. You can answer once it reconnects."))
    compose.onNode(hasText("Allow once")).assertDoesNotExist()
    onHost { host.refuseUpgrades = null }
    awaitNode(hasText("Allow once"))
  }

  @Test
  @Config(sdk = [34], qualifiers = "w720dp-h360dp-land")
  fun aSubagentsApprovalStaysWithinReachUnderFullListsInLandscape() {
    onHost { world.ask(THREAD, listOf("rq-old" to "Run ls?")) }
    val stale = runBlocking { withTimeout(WAIT_MS) { screen.model.first { model -> model.requests.any { it.answerable } } } }.requests.filterIsInstance<ApprovalCard>().single().choices.first()
    onHost { world.resolve(THREAD, "rq-old") }
    runBlocking { withTimeout(WAIT_MS) { screen.model.first { it.requests.isEmpty() } } }
    repeat(OPERATIONS) { screen.act(ThreadAction.Respond(stale)) }
    onHost {
      world.queue(THREAD, (1..QUEUED).map { "queued $it" }, paused = true)
      world.nest(CHILD, THREAD)
      world.ask(CHILD, listOf("rq-reach" to "Run ls?"))
    }
    runBlocking { withTimeout(WAIT_MS) { screen.model.first { it.operations.size == OPERATIONS && it.queue.messages.size == QUEUED } } }
    awaitNode(hasText("Allow once"))

    for (button in listOf(hasText("Allow once"), hasText("Decline"))) {
      assertFullyShown(button)
    }
    compose.onNode(hasText("Allow once")).assertIsDisplayed().performClick()
    awaitSent(RESPOND)
    assertEquals(listOf<String?>("rq-reach"), responses().map { it.string("requestId") })
  }

  @Test
  fun aSubagentsQuestionIsOneTapAwayFromItsParent() {
    onHost {
      world.nest(CHILD, THREAD)
      world.askQuestions(CHILD, listOf("rq-a" to "Card A"))
    }
    val line = hasText(CHILD_TITLE, substring = true)
    awaitNode(line)
    compose.onNode(line).performSemanticsAction(SemanticsActions.OnClick)
    assertEquals(listOf(ThreadRef(ref.environmentId, ThreadId(CHILD))), openedThreads)
  }

  @Test
  fun aSubagentItsProviderRunsSaysWhoseItIsAndWhereItRunsAndOffersNoMessageField() {
    onHost { world.nest(THREAD, CHILD, byProvider = true) }
    awaitNode(hasText("This subagent takes no messages"))
    awaitNode(hasText("Subagent of $CHILD_TITLE"))
    compose.onNode(hasSetTextAction()).assertDoesNotExist()
    compose.onNode(hasText("Subagent of $CHILD_TITLE")).performClick()
    awaitNode(hasText("Checkout · Full access", substring = true))
  }

  @Test
  fun answersOnACardOutliveAVisitToAnotherCard() {
    onHost { world.askQuestions(THREAD, listOf("rq-a" to "Card A", "rq-b" to "Card B")) }
    awaitNode(hasText("1 of 2"))
    answerCardA()

    compose.onNode(hasContentDescription("Next request")).performClick()
    awaitNode(hasText("Card B"))
    compose.onNode(hasContentDescription("Previous request")).performClick()
    awaitNode(hasText("Which branch?"))
    compose.onNode(cardField).assert(hasText("feature/x"))

    compose.onNode(hasText("Submit answers")).assertIsDisplayed().performClick()
    awaitSent(RESPOND)
    assertEquals(listOf("""{"targets":["web"],"branch":"feature/x"}"""), responses().map { it["answers"].toString() })
  }

  @Test
  fun declineFeedbackForASubagentOutlivesADisconnect() {
    onHost {
      world.nest(CHILD, THREAD)
      world.ask(CHILD, listOf("rq-a" to "Run ls?"), feedback = true)
    }
    awaitNode(hasText("Decline with feedback"))
    compose.onNode(hasText("Decline with feedback")).performScrollTo().performClick()
    compose.onNode(cardField).performScrollTo().performTextInput("use staging")

    onHost {
      host.refuseUpgrades = UNAVAILABLE
      host.killAll()
    }
    awaitStatus { it != ThreadStatus.Current }
    compose.waitForIdle()
    compose.onNode(hasText("Decline")).assertDoesNotExist()
    onHost { host.refuseUpgrades = null }
    awaitStatus { it == ThreadStatus.Current }
    awaitNode(hasText("Allow once"))
    compose.onNode(cardField).assert(hasText("use staging"))

    compose.onNode(hasText("Decline")).performClick()
    awaitSent(RESPOND)
    assertEquals(listOf<String?>("use staging"), responses().map { it.string("feedback") })
  }

  @Test
  fun answersOnAnUnchangedQuestionOutliveRestoringOnAFreshCore() {
    onHost { world.askQuestions(THREAD, listOf("rq-a" to "Card A")) }
    answerCardA(listOf("api", "web"))

    restoreOnAFreshCore()
    awaitNode(hasText("Which branch?"))
    compose.onNode(cardField).assert(hasText("feature/x"))

    compose.onNode(hasText("Submit answers")).assertIsDisplayed().performClick()
    awaitSent(RESPOND)
    assertEquals(listOf("""{"targets":["api","web"],"branch":"feature/x"}"""), responses().map { it["answers"].toString() })
  }

  @Test
  fun answersOnAQuestionWhoseCardTheHostHeldBackComeBackWithTheCard() {
    onHost { world.askQuestions(THREAD, listOf("rq-a" to "Card A")) }
    answerCardA()

    restoreOnAFreshCore(whileAway = { onHost { world.withholdCard("rq-a") } })
    awaitNode(hasText("Waiting for the host to send this request"))
    awaitStatus { it == ThreadStatus.Current }
    compose.waitForIdle()
    onHost { world.replayCard(THREAD, "rq-a") }
    awaitNode(hasText("Which branch?"))
    compose.onNode(cardField).assert(hasText("feature/x"))

    compose.onNode(hasText("Submit answers")).assertIsDisplayed().performClick()
    awaitSent(RESPOND)
    assertEquals(listOf("""{"targets":["web"],"branch":"feature/x"}"""), responses().map { it["answers"].toString() })
  }

  @Test
  fun answersOnAQuestionTheHostReplacedUnderTheSameIdAreNotRestored() {
    onHost { world.askQuestions(THREAD, listOf("rq-a" to "Card A")) }
    answerCardA()

    restoreOnAFreshCore(whileAway = { onHost { world.askQuestions(THREAD, listOf("rq-a" to "Card A, reworded")) } })
    awaitNode(hasText("Card A, reworded"))
    compose.onNode(hasText("web")).assertIsNotSelected()
    compose.onNode(hasText("web")).performScrollTo().performClick()
    compose.onNode(hasText("Next")).performClick()
    compose.onNode(hasText("Other answer")).performScrollTo().performClick()
    compose.onNode(cardField).assert(hasText(""))
    compose.onNode(hasText("Submit answers")).assertIsNotEnabled()
  }

  @Test
  fun anAnswerableCardThatArrivesTakesFocusFromAWaitingOne() {
    onHost { world.ask(THREAD, listOf("rq-waiting" to null)) }
    awaitNode(hasText("Waiting for the host to send this request"))
    onHost { world.ask(THREAD, listOf("rq-deploy" to "Deploy to staging?")) }
    awaitNode(hasText("2 of 2"))
    compose.onNode(hasText("Allow once")).assertExists()
  }

  @Test
  fun aCardTheUserChoseKeepsFocusWhenAnotherArrives() {
    onHost { world.ask(THREAD, listOf("rq-waiting" to null, "rq-deploy" to "Deploy to staging?")) }
    awaitNode(hasText("2 of 2"))
    compose.onNode(hasContentDescription("Previous request")).performClick()
    awaitNode(hasText("1 of 2"))
    onHost { world.ask(THREAD, listOf("rq-later" to "Run ls?")) }
    awaitNode(hasText("1 of 3"))
    compose.onNode(hasText("Waiting for the host to send this request")).assertExists()
  }

  @Test
  @Config(sdk = [34], qualifiers = "w720dp-h360dp-land")
  fun aQuestionKeepsItsStepperAndAnswersInViewUnderManyOperationsInLandscapeWithLargeText() {
    fontScale.floatValue = 2f
    onHost { world.ask(THREAD, listOf("rq-old" to "Run ls?")) }
    val stale = runBlocking { withTimeout(WAIT_MS) { screen.model.first { model -> model.requests.any { it.answerable } } } }.requests.filterIsInstance<ApprovalCard>().single().choices.first()
    onHost { world.resolve(THREAD, "rq-old") }
    runBlocking { withTimeout(WAIT_MS) { screen.model.first { it.requests.isEmpty() } } }
    repeat(OPERATIONS) { screen.act(ThreadAction.Respond(stale)) }
    runBlocking { withTimeout(WAIT_MS) { screen.model.first { it.operations.size == OPERATIONS } } }
    onHost { world.askQuestions(THREAD, listOf("rq-a" to "Card A", "rq-b" to "Card B")) }
    awaitNode(hasText("1 of 2"))

    assertFullyShown(hasContentDescription("Previous request"))
    assertFullyShown(hasText("1 of 2"))
    assertFullyShown(hasContentDescription("Next request"))
    val answers = compose.onNode(hasScrollAction() and hasAnyDescendant(hasText("Card A"))).fetchSemanticsNode().boundsInWindow.height
    val screen = compose.onRoot().fetchSemanticsNode().size.height
    assertTrue(answers >= screen / 4f, "the answers get $answers of a $screen screen")
    fun reveal(answer: SemanticsMatcher) {
      compose.onNode(answer).performScrollTo()
      assertFullyShown(answer)
    }
    reveal(hasText("api"))
    reveal(hasText("web"))
    compose.onNode(hasText("web")).performClick()
    assertFullyShown(hasText("Next"))
    compose.onNode(hasText("Next")).performClick()
    reveal(hasText("develop"))
    reveal(hasText("Other answer"))
    compose.onNode(hasText("Other answer")).performClick()
    reveal(cardField)
    assertFullyShown(hasText("Submit answers"))
  }

  @Test
  @Config(sdk = [34], qualifiers = "w720dp-h360dp-land")
  fun aLongQueueLeavesEveryCancelAndThePendingApprovalWithinReachInLandscape() {
    onHost { world.queue(THREAD, (1..QUEUED).map { "queued $it" }, paused = true) }
    onHost { world.ask(THREAD, listOf("rq-q" to "Run ls?")) }
    runBlocking { withTimeout(WAIT_MS) { screen.model.first { it.queue.messages.size == QUEUED && it.requests.isNotEmpty() } } }
    compose.waitForIdle()

    assertFullyShown(hasText("Allow once"))
    compose.onNode(hasScrollToNodeAction() and hasAnyDescendant(hasContentDescription("Take out of the queue"))).performScrollTo().performScrollToNode(hasText("queued $QUEUED"))
    assertFullyShown(hasText("queued $QUEUED"))
    val last = compose.onNode(hasText("queued $QUEUED")).fetchSemanticsNode().boundsInRoot
    val inTheLastRow = SemanticsMatcher("in the last row") { kotlin.math.abs(it.boundsInRoot.center.y - last.center.y) < last.height / 4 }
    compose.onNode(hasContentDescription("Take out of the queue") and inTheLastRow).assertIsDisplayed().performClick()
    awaitSent(CANCEL_QUEUED)
    compose.onNode(hasText("Allow once")).assertIsDisplayed().performClick()
    awaitSent(RESPOND)
  }

  @Test
  fun aStreamingReplyRecomposesNeitherTheBottomPanelsNorTheComposer() {
    compose.onNode(hasSetTextAction()).performTextInput(LONG_PROMPT)
    compose.onNode(hasContentDescription("Send")).performClick()
    awaitNode(hasContentDescription("Stop"))
    fun replyChars(model: ThreadModel) = model.rows.filterIsInstance<AssistantMessageRow>().lastOrNull { it.streaming }?.text?.length ?: 0
    fun streamOneToken() {
      val shown = replyChars(screen.model.value)
      tokens.trySend(Unit)
      val streamed = runBlocking { withTimeout(WAIT_MS) { screen.model.first { replyChars(it) > shown } } }
      compose.waitForIdle()
      screen.reportTheFrameRobolectricNeverDraws(streamed)
    }
    streamOneToken()
    val panels = counts["BottomPanels"]
    val composer = counts["Composer"]
    val capsule = counts["RunCapsule"]
    repeat(3) { streamOneToken() }
    val streaming = screen.model.value.stop != null
    assertTrue(streaming, "the reply was still streaming at the end of the window")
    assertEquals(panels to composer, counts["BottomPanels"] to counts["Composer"], "tokens arrived and the bottom of the screen stayed put")
    assertEquals(capsule, counts["RunCapsule"], "nor did they redraw what runs")

    compose.onNode(hasSetTextAction()).performTextInput("x")
    compose.waitForIdle()
    assertTrue(counts["Composer"] > composer, "the count sees a composition the composer does need")
  }

  private fun press(matcher: SemanticsMatcher) {
    val center = compose.onNode(matcher).fetchSemanticsNode().boundsInRoot.center
    compose.onRoot().performTouchInput { down(Offset(center.x, center.y)) }
    compose.waitForIdle()
  }

  private fun release() {
    compose.onRoot().performTouchInput { up() }
    compose.waitForIdle()
  }

  private fun assertFullyShown(matcher: SemanticsMatcher) {
    val node = compose.onNode(matcher).assertIsDisplayed().fetchSemanticsNode()
    assertEquals(node.size.height.toFloat(), node.boundsInWindow.height, 1f, "the whole of it is on screen")
  }

  private fun author(fields: String) = Json.parseToJsonElement(fields) as JsonObject

  private fun answerCardA(targets: List<String> = listOf("web")) {
    awaitNode(hasText("Card A"))
    for (target in targets) compose.onNode(hasText(target)).performScrollTo().performClick()
    compose.onNode(hasText("Next")).performClick()
    compose.onNode(hasText("Other answer")).performScrollTo().performClick()
    compose.onNode(cardField).performScrollTo().performTextInput("feature/x")
    compose.onNode(cardField).assert(hasText("feature/x"))
  }

  private fun restoreOnAFreshCore(whileAway: () -> Unit = {}) {
    away = true
    restoration.emulateSavedInstanceStateRestore()
    whileAway()
    core = pairedCore("cards-press-restored")
    away = false
    returns.intValue++
  }

  private fun reopenTheScreen() {
    leaveTheScreen()
    showTheScreen()
  }

  private fun leaveTheScreen() {
    away = true
    returns.intValue++
    compose.waitForIdle()
  }

  private fun showTheScreen() {
    away = false
    returns.intValue++
    compose.waitForIdle()
  }

  private fun awaitStatus(match: (ThreadStatus) -> Boolean) {
    runBlocking { withTimeout(WAIT_MS) { screen.model.first { match(it.status) } } }
  }

  private fun awaitSettled() {
    awaitStatus { it == ThreadStatus.Current }
    compose.waitUntil(WAIT_MS) { core.facts.value[ref.environmentId]?.abilities != null }
    compose.waitForIdle()
  }

  private val cardField = hasSetTextAction() and !hasTestTag(TEXT_BOX)

  private fun ThreadHandle.reportTheFrameRobolectricNeverDraws(model: ThreadModel) = presented(model)

  private fun responses() = synchronized(world) { world.ledger.committed.values.filter { it.string("type") == RESPOND } }

  private fun awaitNode(matcher: SemanticsMatcher) = compose.waitUntil(WAIT_MS) { compose.onAllNodes(matcher).fetchSemanticsNodes().isNotEmpty() }

  private fun onHost(block: () -> Unit) = runBlocking(socketThread.coroutineContext.minusKey(Job)) { block() }

  private fun sent(kind: String): Boolean = count(kind) > 0

  private fun count(kind: String): Int = synchronized(world) { world.ledger.kinds().count { it == kind } }

  private fun texts(): List<String?> = synchronized(world) { world.ledger.texts() }

  private fun awaitSent(kind: String) {
    compose.waitUntil(WAIT_MS) { sent(kind) }
    assertTrue(sent(kind))
  }

  private fun realMs(): Long = Instant.now().toEpochMilli()

  private companion object {
    const val THREAD = "thread-3"
    const val CHILD = "thread-4"
    const val CHILD_TITLE = "Keep drafts"
    const val EARLIER_CHILD = "thread-2"
    const val EARLIER_CHILD_TITLE = "Fix scroll jump"
    const val RESPOND = "runtime-request.respond"
    const val INTERRUPT = "run.interrupt"
    const val CANCEL_QUEUED = "queued-run.cancel"
    const val QUEUED = 20
    const val WAIT_MS = 15_000L
    const val OPERATIONS = 8
    const val UNAVAILABLE = 503
    const val LONG_PROMPT = "Walk me through every screen that changed and why it changed."
  }
}
