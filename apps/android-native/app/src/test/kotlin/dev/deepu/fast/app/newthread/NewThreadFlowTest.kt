package dev.deepu.fast.app.newthread

import androidx.activity.ComponentActivity
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isEnabled
import androidx.compose.ui.test.junit4.StateRestorationTester
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.longClick
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipeUp
import dev.deepu.fast.app.FastAppRoot
import dev.deepu.fast.app.LaunchRequest
import dev.deepu.fast.app.corePlatform
import dev.deepu.fast.app.coreScope
import dev.deepu.fast.app.fakeSocketThread
import dev.deepu.fast.app.pair.Pairings
import dev.deepu.fast.app.pairNow
import dev.deepu.fast.app.startInFront
import dev.deepu.fast.app.theme.FastThemeProvider
import dev.deepu.fast.app.ui.Words
import dev.deepu.fast.core.actions.ThreadCommand
import dev.deepu.fast.core.attach.ImageSource
import dev.deepu.fast.core.fakehost.FakeHost
import dev.deepu.fast.core.fakehost.FakeWorld
import dev.deepu.fast.core.fakehost.InMemoryVault
import dev.deepu.fast.core.fakehost.Reply
import dev.deepu.fast.core.net.string
import dev.deepu.fast.core.newthread.Shared
import dev.deepu.fast.core.runtime.T3Core
import java.io.File
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** New threads as a person makes them: from Home, from another app, in the background and after something went wrong. */
@RunWith(RobolectricTestRunner::class)
@org.robolectric.annotation.GraphicsMode(org.robolectric.annotation.GraphicsMode.Mode.NATIVE)
@Config(sdk = [34])
class NewThreadFlowTest {
  @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

  private val scope = coreScope()
  private val socketThread = fakeSocketThread()
  private val host = FakeHost(socketThread).apply { keepsFrames = false }
  private val world = FakeWorld(host, socketThread)
  private lateinit var core: T3Core
  private lateinit var shares: Shares
  private val window = ShareWindow("window")

  @After
  fun close() {
    scope.cancel()
    socketThread.cancel()
  }

  @Test
  fun aThreadStartsFromTheSheetInTheBackgroundAndTheNextOneCanBeWrittenAtOnce() {
    world.launchScript = { Reply.Silent }
    show()
    compose.onNode(NEW_THREAD).performClick()
    compose.onNode(FIELD).assertIsFocused().performTextInput("First of two")
    await(START)
    compose.onNode(START).performClick()
    await(hasText("Starting…", substring = true))
    compose.onNode(FIELD).assertDoesNotExist()
    compose.onNode(NEW_THREAD).performClick()
    compose.onNode(FIELD).assert(hasText("")).performTextInput("Second of two")
    await(START)
    compose.onNode(START).performClick()
    compose.waitUntil(WAIT_MS) { host.requestsFor(FakeWorld.LAUNCH).size == 2 }
    await(hasText("First of two"))
    await(hasText("Second of two"))
  }

  @Test
  fun growingTheSheetIntoThePageKeepsTheFieldAndClosingItLeavesTheDraftOnHome() {
    show()
    compose.onNode(NEW_THREAD).performClick()
    compose.onNode(FIELD).performTextInput("Keep me")
    compose.onNode(hasContentDescription("Open the whole page")).performClick()
    await(hasText("What should we build"))
    compose.onNode(FIELD).assertIsFocused().assert(hasText("Keep me"))
    compose.onNode(hasContentDescription("Back")).performClick()
    await(hasText("Keep me"))
    await(hasText("Draft", substring = true))
    compose.onNode(hasText("Keep me")).performClick()
    await(FIELD)
    compose.onNode(FIELD).assert(hasText("Keep me"))
    await(hasText("What should we build"))
  }

  @Test
  fun swipingUpOnNewThreadOpensTheWholePageDirectly() {
    show()
    compose.onNode(NEW_THREAD).performTouchInput { swipeUp(startY = bottom, endY = -height.toFloat(), durationMillis = 180) }
    await(hasText("What should we build"))
    compose.onNode(hasContentDescription("Open the whole page")).assertDoesNotExist()
  }

  @Test
  fun aComputerWithoutProjectsOffersTheNativeFolderPicker() {
    host.onStream("orchestration.subscribeShell") {
      it.emit(Json.parseToJsonElement("""{"kind":"snapshot","snapshot":{"schemaVersion":2,"snapshotSequence":1,"threads":[],"archivedThreads":[],"projects":[]}}"""))
    }
    show()
    compose.onNode(NEW_THREAD).performClick()
    await(hasText("Add project"))
    compose.onNode(hasText("Add project")).performClick()
    await(hasText("Local folder"))
    compose.onNode(hasText("Clone URL")).assertExists()
  }

  @Test
  fun disablingQuickComposeRemovesTheHoldHintAndOpensThePageOnTap() {
    compose.activity.getSharedPreferences("appearance", 0).edit().putBoolean("quickCompose", false).apply()
    show()
    await(NEW_THREAD and SemanticsMatcher.keyNotDefined(SemanticsActions.OnLongClick))
    compose.onNode(NEW_THREAD).performClick()
    await(hasText("What should we build"))
    compose.onNode(hasContentDescription("Open the whole page")).assertDoesNotExist()
  }

  @Test
  fun holdingTheComposeButtonOpensTheWholePage() {
    show()
    compose.onNode(NEW_THREAD).performTouchInput { longClick() }
    await(hasText("What should we build"))
    compose.onNode(FIELD).assertExists()
  }

  @Test
  fun aDiscardedDraftComesBackWithUndo() {
    show()
    write("Not this one")
    compose.onNode(hasContentDescription("Discard Not this one")).performClick()
    await(hasText("Draft discarded"))
    compose.onNode(hasText("Not this one")).assertDoesNotExist()
    compose.onNode(NEW_THREAD).performTouchInput { longClick() }
    await(hasContentDescription("Back"))
    compose.waitForIdle()
    compose.onNode(hasText("Draft discarded")).assertDoesNotExist()
    compose.onNode(hasContentDescription("Back")).performClick()
    await(hasText("Draft discarded"))
    compose.onNode(hasText("Undo")).performClick()
    await(hasText("Not this one"))
    compose.onNode(hasText("Draft discarded")).assertDoesNotExist()
  }

  @Test
  fun aDiscardedDraftAndAThreadActionShareOneBarAndTheNewestIsInIt() {
    show()
    write("First out")
    write("Second out")
    val thread = core.threads.value.rows.first().ref
    compose.onNode(hasContentDescription("Discard First out")).performClick()
    await(hasText("Draft discarded"))
    compose.runOnUiThread { core.perform(thread, ThreadCommand.Archive, core.choices(thread)) }
    await(hasText("Archived", substring = true))
    compose.onNode(hasText("Draft discarded")).assertDoesNotExist()
    compose.onNode(hasContentDescription("Discard Second out")).performClick()
    await(hasText("Draft discarded"))
    compose.onNode(hasText("Archived", substring = true)).assertDoesNotExist()
    compose.onNode(hasText("Undo")).performClick()
    await(hasText("Second out"))
    compose.onNode(hasText("Undo")).assertDoesNotExist()
  }

  @Test
  fun aRefusedThreadSaysWhyOnHomeAndRetryStartsItOnce() {
    world.launchRefusal = "Provider codex is disabled."
    show()
    compose.onNode(NEW_THREAD).performClick()
    compose.onNode(FIELD).performTextInput("Fix it")
    await(START)
    compose.onNode(START).performClick()
    await(hasText("Provider codex is disabled.", substring = true))
    world.launchRefusal = null
    compose.onNode(hasText("Retry")).performClick()
    compose.waitUntil(WAIT_MS) { core.unsent.value.isEmpty() }
    assertEquals(1, world.launched.size)
  }

  @Test
  fun twoSharesHandedOverBeforeTheFirstIsLookedAtAreBothKept() {
    show()
    compose.runOnUiThread {
      shares.offer(Share("one", "Shared one", emptyList()))
      shares.offer(Share("two", "Shared two", emptyList()))
    }
    compose.waitUntil(WAIT_MS) { heldTexts().let { all -> listOf("Shared one", "Shared two").all { shared -> all.any { shared in it } } } }
  }

  @Test
  fun aShareWithNoHostPairedWaitsThroughPairingAndARecreatedScreen() {
    val restore = show(paired = false)
    compose.runOnUiThread { shares.offer(Share("one", "Shared early", emptyList(), window.id)) }
    until { core.unsent.value.isNotEmpty() && shares.arrived.value == null }
    restore.emulateSavedInstanceStateRestore()
    core.pairNow(world)
    await(FIELD)
    compose.onNode(FIELD).assert(hasText("Shared early"))
  }

  @Test
  fun aShareHandedBackAfterItWasStoredIsNotAddedAgain() {
    show()
    compose.onNode(NEW_THREAD).performClick()
    compose.waitForIdle()
    val share = Share("one", "Once", emptyList(), window.id, into = window.writing)
    compose.runOnUiThread { shares.offer(share) }
    await(FIELD and hasText("Once"))
    compose.waitUntil(WAIT_MS) { shares.unstored.isEmpty() }
    compose.runOnUiThread { shares.offer(share) }
    compose.waitForIdle()
    assertEquals(listOf("Once"), heldTexts())
  }

  @Test
  fun aShareJoinsTheThreadBeingWritten() {
    show()
    compose.onNode(NEW_THREAD).performClick()
    compose.onNode(FIELD).performTextInput("About this:")
    compose.waitForIdle()
    compose.runOnUiThread { shares.offer(Share("one", "https://example.com", emptyList(), window.id, into = window.writing)) }
    await(hasText("About this:\n\nhttps://example.com"))
    compose.onNode(FIELD).performTextReplacement("Done")
    compose.waitForIdle()
    compose.onNode(hasContentDescription("Close and keep the draft")).performClick()
    compose.waitUntil(WAIT_MS) { core.unsent.value.map { it.line } == listOf("Done") }
  }

  @Test
  fun pullingTheSheetUpOpensThePage() {
    show()
    compose.onNode(NEW_THREAD).performClick()
    compose.onNode(FIELD).performTextInput("Pull")
    compose.onNode(hasContentDescription("Close and keep the draft")).performTouchInput { swipeUp(startY = centerY, endY = centerY - 600f) }
    await(hasText("What should we build"))
    await(hasContentDescription("Back"))
    compose.onNode(FIELD).assert(hasText("Pull"))
  }

  @Test
  fun emptyFavoritesShrinkTheSheetAndTheChosenEffortReachesLaunch() {
    world.codexCapabilities = Json.parseToJsonElement("""{"optionProfileId":"shared"}""") as JsonObject
    world.modelCapabilityProfiles = Json.parseToJsonElement("""{"shared":[{"id":"reasoningEffort","type":"select","label":"Effort","options":[{"id":"low","label":"Low","isDefault":true},{"id":"high","label":"High"}]}]}""") as JsonObject
    show()
    compose.onNode(NEW_THREAD).performClick()
    compose.onNode(FIELD).performTextInput("Use my pick")
    await(hasText("Full access"))
    compose.onNode(hasText("Full access")).performClick()
    await(hasText("Permissions") and isEnabled())
    val tab = hasContentDescription("Favorites")
    val top = compose.onNode(tab).fetchSemanticsNode().boundsInRoot.top
    compose.onNode(tab).performClick()
    await(hasText("Star a model to see it here."))
    assertTrue(compose.onNode(tab).fetchSemanticsNode().boundsInRoot.top > top)
    compose.onNode(hasContentDescription("Codex")).performClick()
    compose.onNode(hasContentDescription("Add GPT-5.4 to favorites")).performClick()
    await(hasContentDescription("Remove GPT-5.4 from favorites"))
    compose.onNode(tab).performClick()
    compose.onNode(hasText("GPT-5.4")).assertIsSelected()
    compose.onNode(hasText("Effort")).performClick()
    compose.onNode(hasText("High")).performClick()
    compose.onNode(hasText("Options")).assertDoesNotExist()
    await(hasText("Effort") and hasText("High") and isEnabled())
    compose.onNode(hasContentDescription("Close model picker")).performClick()
    await(START)
    compose.onNode(START).performClick()
    until { world.launched.size == 1 }
    val sent = host.requestsFor(FakeWorld.LAUNCH).single().payload["modelSelection"] as JsonObject
    assertEquals("""[{"id":"reasoningEffort","value":"high"}]""", sent["options"].toString())
  }

  @Test
  fun theSheetSaysWhatStartWillDoAndAccessPickedOnThePageSurvivesARebuiltScreen() {
    val restore = show()
    compose.onNode(NEW_THREAD).performClick()
    await(hasText("Full access"))
    compose.onNode(hasText("Full access")).performClick()
    await(hasText("Permissions") and isEnabled())
    compose.onNode(hasText("Permissions")).performClick()
    compose.onNode(hasText("Ask first")).performClick()
    compose.onNode(hasText("Options")).assertDoesNotExist()
    await(hasText("Permissions") and hasText("Ask first") and isEnabled())
    compose.onNode(hasContentDescription("Close model picker")).performClick()
    await(hasText("Ask first"))
    restore.emulateSavedInstanceStateRestore()
    await(FIELD)
    val draft = checkNotNull(window.writing)
    compose.waitForIdle()
    val taken = core.newThread(draft)
    assertEquals("Ask first", Words.access(taken.model.value.runtime))
    taken.close()
  }

  @Test
  fun aDraftOpenedInAnotherWindowLeavesThisOne() {
    show()
    compose.onNode(NEW_THREAD).performClick()
    compose.onNode(FIELD).performTextInput("Written here")
    compose.waitForIdle()
    val other = core.newThread(checkNotNull(window.writing))
    compose.waitUntil(WAIT_MS) { compose.onAllNodes(FIELD).fetchSemanticsNodes().isEmpty() }
    assertEquals("Written here", other.model.value.text)
    other.close()
  }

  @Test
  fun aShareThatCameToAnotherWindowNeitherOpensHereNorJoinsWhatIsWrittenHere() {
    show()
    compose.onNode(NEW_THREAD).performClick()
    compose.onNode(FIELD).performTextInput("Written here")
    compose.runOnUiThread { shares.offer(Share("one", "Shared there", emptyList(), "other")) }
    until { core.unsent.value.any { it.line == "Shared there" } }
    compose.waitForIdle()
    compose.onNode(FIELD).assert(hasText("Written here"))
  }

  @Test
  fun aLaunchThatMayHaveStartedIsGivenUpOnlyWithASecondTap() {
    world.launchFailsAfterMaking = true
    host.faults.drop { it.tag == "Chunk" && "\"kind\":\"thread.updated\"" in it.text }
    show()
    compose.onNode(NEW_THREAD).performClick()
    compose.onNode(FIELD).performTextInput("Run once")
    await(START)
    compose.onNode(START).performClick()
    await(hasText("May have started", substring = true))
    compose.onNode(hasText("Run once")).performClick()
    await(hasText("Edit"))
    compose.onNode(FIELD).assertDoesNotExist()
    compose.onNode(hasText("Edit")).performClick()
    await(hasText("may already be running", substring = true))
    compose.onNode(FIELD).assertDoesNotExist()
    compose.onNode(hasText("Edit anyway")).performClick()
    await(FIELD)
    compose.onNode(FIELD).assert(hasText("Run once"))
  }

  @Test
  fun aShareThisPhoneCannotStoreSaysSoUntilItCan() {
    var full = true
    show { core ->
      object : T3Core by core {
        override suspend fun share(id: String, text: String, images: List<ImageSource>, into: String?): Shared? =
          core.share(id, text, images, into)?.let { if (full) Shared(it.draft, saved = false, it.images) else it }
      }
    }
    compose.runOnUiThread { shares.offer(Share("one", "Keep me", emptyList(), "other")) }
    await(hasText(SHARE_STUCK))
    assertEquals(listOf("one"), shares.unstored.map { it.id })
    full = false
    compose.onNode(hasText("Try again")).performClick()
    until { shares.unstored.isEmpty() }
    await(hasText("Keep me"))
    compose.onNode(hasText(SHARE_STUCK)).assertDoesNotExist()
  }

  @Test
  fun aHostThatStartsThreadsInWorktreesTakesOneTapFromTheSheet() {
    world.startsInWorktree = true
    for (each in PROJECTS) world.git.init(each, listOf("fix/scroll", "main"))
    show()
    compose.onNode(NEW_THREAD).performClick()
    compose.onNode(FIELD).performTextInput("Work apart")
    await(hasText("New worktree from main", substring = true))
    await(START)
    compose.onNode(START).performClick()
    until { world.launched.size == 1 }
    assertEquals("main", (host.requestsFor(FakeWorld.LAUNCH).single().payload["workspaceStrategy"] as JsonObject).string("baseRef"))
  }

  @Test
  fun aBranchFoundOnThePageIsWhereTheWorktreeStarts() {
    for (each in PROJECTS) world.git.init(each, listOf("fix/scroll", "main") + List(60) { "topic/$it" })
    show()
    compose.onNode(NEW_THREAD).performTouchInput { longClick() }
    compose.onNode(FIELD).performTextInput("Start here")
    await(hasText("Current checkout"))
    compose.onNode(hasText("Current checkout")).performClick()
    await(hasText("New worktree"))
    compose.onNode(hasText("New worktree")).performSemanticsAction(SemanticsActions.OnClick)
    await(hasText("main · default"))
    compose.onNode(hasText("fix/scroll · current")).assertExists()
    compose.onNode(hasContentDescription("Search branches")).performScrollTo().performTextInput("topic/59")
    await(hasText("topic/59") and hasClickAction() and !hasSetTextAction())
    compose.onNode(hasText("topic/59") and hasClickAction() and !hasSetTextAction()).performClick()
    await(START)
    compose.onNode(START).performClick()
    until { world.launched.size == 1 }
    assertEquals("topic/59", (host.requestsFor(FakeWorld.LAUNCH).single().payload["workspaceStrategy"] as JsonObject).string("baseRef"))
  }

  private fun write(text: String) {
    compose.onNode(NEW_THREAD).performClick()
    compose.onNode(FIELD).performTextInput(text)
    compose.waitForIdle()
    compose.onNode(hasContentDescription("Close and keep the draft")).performClick()
    await(hasText(text))
  }

  /** Every draft's text, on screen or waiting. */
  private fun heldTexts(): List<String> {
    val fields = compose.onAllNodes(FIELD).fetchSemanticsNodes().map { it.config[SemanticsProperties.EditableText].text }
    return core.unsent.value.map { it.line } + fields
  }

  private fun show(paired: Boolean = true, sharing: (T3Core) -> T3Core = { it }): StateRestorationTester {
    val dir = File(compose.activity.filesDir, "new-thread").apply { deleteRecursively() }
    core = T3Core(corePlatform(dir, InMemoryVault(), host, host, scope, { "test" }))
    core.startInFront()
    if (paired) {
      core.pairNow(world)
      runBlocking { withTimeout(WAIT_MS) { core.facts.first { facts -> facts.values.any { it.providers.isNotEmpty() } } } }
    }
    shares = Shares(sharing(core), { null }, CoroutineScope(scope.coroutineContext + Dispatchers.Main.immediate))
    val pairings = Pairings(core, scope)
    val restore = StateRestorationTester(compose)
    restore.setContent { FastThemeProvider { FastAppRoot(core, pairings, shares, mutableIntStateOf(0), MutableStateFlow(LaunchRequest(1)), window = window) } }
    compose.waitForIdle()
    return restore
  }

  private fun await(matcher: SemanticsMatcher) = compose.waitUntil(WAIT_MS) { compose.onAllNodes(matcher).fetchSemanticsNodes().isNotEmpty() }

  /** Waits for [condition], which work on the main thread makes true without anything on screen. */
  private fun until(condition: () -> Boolean) =
    compose.waitUntil(WAIT_MS) {
      compose.waitForIdle()
      condition()
    }

  private companion object {
    val PROJECTS = listOf("/work/project-app", "/work/project-site")
    val NEW_THREAD = hasContentDescription("New thread")
    val FIELD = hasSetTextAction()
    val START = hasContentDescription("Start") and isEnabled()
    const val WAIT_MS = 15_000L
  }
}
