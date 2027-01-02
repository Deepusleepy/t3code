package dev.deepu.fast.app.thread

import android.graphics.Bitmap
import android.graphics.Canvas
import android.view.View
import androidx.activity.ComponentActivity
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertHeightIsAtLeast
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasScrollToIndexAction
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isEnabled
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.longClick
import androidx.compose.ui.test.onLast
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performScrollToIndex
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.unit.dp
import androidx.core.graphics.Insets
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import dev.deepu.fast.app.AppRig
import dev.deepu.fast.app.picker.PickerWords
import dev.deepu.fast.app.ui.TEXT_BOX
import dev.deepu.fast.core.fakehost.Reply
import dev.deepu.fast.core.net.string
import java.io.File
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.RuleChain
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], qualifiers = "w393dp-h852dp-xhdpi")
class RunControlTest {
  private val compose = createAndroidComposeRule<ComponentActivity>()
  private val rig = AppRig(compose)

  @get:Rule val rules: RuleChain = RuleChain.outerRule(compose).around(rig)

  private val title = "Fix scroll jump"
  private val thread = "thread-2"

  private fun open(dark: Boolean = false) {
    rig.pair(title)
    rig.show(dark = dark)
    rig.waitFor(title)
    compose.onNode(hasText(title)).performClick()
    rig.waitFor { shown(hasTestTag(TEXT_BOX)) }
  }

  private val box get() = compose.onNode(hasTestTag(TEXT_BOX))

  private fun shown(matcher: SemanticsMatcher) = compose.onAllNodes(matcher).fetchSemanticsNodes().isNotEmpty()

  private fun has(label: String) = shown(hasContentDescription(label))

  private fun tap(label: String) {
    rig.waitFor { has(label) }
    compose.onNode(hasContentDescription(label)).performClick()
  }

  private fun sent(type: String): List<JsonObject> = synchronized(rig.world) { rig.world.ledger.committed.values.filter { it.string("type") == type } }

  private fun awaitSent(type: String): JsonObject {
    rig.waitFor { sent(type).isNotEmpty() }
    return sent(type).last()
  }

  private fun raiseKeyboard() =
    compose.runOnUiThread {
      val keyboard = (330 * compose.activity.resources.displayMetrics.density).toInt()
      val insets = WindowInsetsCompat.Builder().setInsets(WindowInsetsCompat.Type.ime(), Insets.of(0, 0, 0, keyboard)).setVisible(WindowInsetsCompat.Type.ime(), true).build()
      ViewCompat.dispatchApplyWindowInsets(compose.activity.findViewById<View>(android.R.id.content), insets)
    }

  private fun top(matcher: SemanticsMatcher) = compose.onNode(matcher).fetchSemanticsNode().boundsInRoot.top

  @Test
  fun stopMovesToThreadActionsWhileTheBoxHoldsText() {
    open()
    rig.world.work(thread)
    rig.waitFor { has("Stop") }
    box.performTextInput("Also check the tablet")
    compose.waitForIdle()
    compose.onNode(hasContentDescription("Stop")).assertDoesNotExist()
    tap("Thread actions")
    compose.onNodeWithText("Stop").performClick()
    awaitSent("run.interrupt")
  }

  @Test
  fun aSlowStopSaysSoAndStillTakesAMessageForLater() {
    open()
    rig.world.stopSlowly(thread)
    rig.world.work(thread)
    rig.waitFor { has("Stop") }
    rig.world.elsewhere(thread, "run.interrupt", "runId" to "$thread-run-5")
    rig.waitFor { has("Stopping") }
    box.performTextInput("Next")
    rig.waitFor { has("Send later") }
  }

  @Test
  fun aQuestionLeavesTheBoxAndStopOnTheScreen() {
    open()
    rig.world.askQuestions(thread, listOf("q1" to "Release plan"))
    rig.waitFor("Which targets?")
    assertTrue(has("Stop"))
    assertTrue(has("Attach"))
  }

  @Test
  fun requestNavigationKeepsTheSelectedQuestionAndAnswerWhenAnotherRequestResolves() {
    open()
    rig.world.askQuestions(thread, listOf("first" to "First task", "second" to "Second task"))
    rig.waitFor("1 of 2")
    tap("Next request")
    rig.waitFor("Second task")
    compose.onNode(hasText("api")).performClick()
    compose.onNode(hasText("Next")).performClick()
    rig.waitFor("Which branch?")
    compose.onNode(hasText("Other answer")).performClick()
    compose.onNode(hasContentDescription("Type your answer")).performTextInput("release")
    tap("Collapse request")
    rig.world.resolve(thread, "first")
    rig.waitFor { !has("Next request") }
    tap("Expand request")
    compose.onNode(hasContentDescription("Type your answer")).assert(hasText("release"))
    compose.onNode(hasText("Back")).performClick()
    compose.onNode(hasText("api")).assertIsSelected()
    assertTrue(sent("runtime-request.respond").isEmpty())
  }

  @Test
  @Config(sdk = [34], qualifiers = "w900dp-h540dp-land-xhdpi")
  fun aLandscapeQuestionKeepsItsStepAndDraftAsTheQueueAppearsAndEmpties() {
    open()
    rig.world.askQuestions(thread, listOf("q" to "Release plan"))
    rig.waitFor("Which targets?")
    compose.onNode(hasText("api")).assertHeightIsAtLeast(48.dp).performScrollTo().performClick()
    compose.onNode(hasText("Next")).performClick()
    compose.onNode(hasText("Other answer")).performScrollTo().performClick()
    val answer = compose.onNode(hasContentDescription("Type your answer"))
    answer.performScrollTo().performTextInput("release")
    rig.world.queue(thread, listOf("Publish later"), paused = false)
    rig.waitFor { has("Take out of the queue") }
    answer.assert(hasText("release"))
    tap("Take out of the queue")
    rig.waitFor { !has("Take out of the queue") }
    answer.assert(hasText("release"))
    compose.onNode(hasText("Submit answers")).performClick()
    assertEquals("""{"targets":["api"],"branch":"release"}""", awaitSent("runtime-request.respond")["answers"].toString())
  }

  @Test
  fun hiddenFeedbackCannotDisableDeclineOrSendAnOldDraft() {
    open()
    for ((id, draft) in listOf("first" to "Do not send", "second" to "")) {
      rig.world.askOne(thread, "question-$id", "Which branch?")
      rig.waitFor("Which branch?")
      rig.world.ask(thread, listOf(id to "Deploy?"), feedback = true, sameRun = true)
      tap("Next request")
      rig.waitFor("Decline with feedback")
      compose.onNode(hasText("Decline with feedback")).assertHeightIsAtLeast(48.dp).performScrollTo().performClick()
      val field = compose.onNode(hasContentDescription("Feedback"))
      field.performScrollTo()
      if (draft.isNotEmpty()) field.performTextInput(draft)
      rig.world.resolve(thread, "question-$id")
      rig.waitFor("Type to decline and redirect")
      field.assertDoesNotExist()
      compose.onNode(hasText("Decline")).assertIsEnabled().performClick()
      rig.waitFor { sent("runtime-request.respond").any { it.string("requestId") == id } }
      val response = sent("runtime-request.respond").last()
      assertEquals("decline", response.string("decision"))
      assertEquals(null, response.string("feedback"))
      rig.waitFor { !rig.shows("Decline") }
      rig.world.complete(thread)
    }
  }

  @Test
  fun aMessageToAWorkingAgentGoesToItUnlessThePersonAsksForLater() {
    open()
    rig.world.work(thread)
    rig.waitFor { has("Stop") }
    box.performTextInput("Look at the header")
    tap("Send to the agent now")
    assertEquals("steer", awaitSent("message.dispatch").string("deliveryIntent"))

    box.performTextInput("Then the footer")
    compose.onNode(hasContentDescription("Send to the agent now")).performTouchInput { longClick() }
    rig.waitFor("Send later")
    compose.onNode(hasText("Send later")).performClick()
    rig.waitFor { sent("message.dispatch").size == 2 }
    assertEquals("queue_after_active", (sent("message.dispatch").last()["dispatchMode"] as JsonObject).string("type"))
    rig.waitFor { has("Take out of the queue") }
    box.assert(hasText(""))
  }

  @Test
  fun anAnswerInWordsGoesFromTheBoxAndComesBackWhenItWasNotTaken() {
    open()
    rig.world.askOne(thread, "q1", "Which branch?")
    rig.waitFor("Type your answer")
    rig.world.resolveUnseen("q1")
    box.performTextInput("release/2.1")
    tap("Send as the answer")
    rig.waitFor { compose.onAllNodes(hasTestTag(TEXT_BOX) and hasText("release/2.1")).fetchSemanticsNodes().isNotEmpty() }
    assertTrue(sent("message.dispatch").isEmpty())

    box.performTextReplacement("")
    rig.world.askOne(thread, "q2", "Which tag?")
    rig.waitFor("Type your answer")
    box.performTextInput("v3")
    assertTrue(rig.shows("Answers"))
    tap("Send as the answer")
    assertEquals("""{"answer":"v3"}""", awaitSent("runtime-request.respond")["answers"].toString())
    box.assert(hasText(""))
  }

  @Test
  fun typingOverAnApprovalThatTakesFeedbackDeclinesWithThoseWordsOnly() {
    open()
    rig.world.ask(thread, listOf("rq" to "Run rm -rf build?"), feedback = true)
    rig.waitFor("Type to decline and redirect")
    assertFalse("the box takes the words, so the card has no second field", rig.shows("Decline with feedback"))
    box.performTextInput("Use the clean task")
    assertTrue(rig.shows("Declines"))
    tap("Decline and send")
    val response = awaitSent("runtime-request.respond")
    assertEquals("decline", response.string("decision"))
    assertEquals("Use the clean task", response.string("feedback"))
    rig.waitFor { shown(hasTestTag(TEXT_BOX) and hasText("")) }
    assertTrue(sent("message.dispatch").isEmpty())
  }

  @Test
  fun aQueuedMessageIsRewrittenInTheBoxWithoutTouchingTheOneBeingWritten() {
    open()
    rig.world.work(thread)
    rig.world.queue(thread, listOf("Update the docs"), paused = false)
    rig.waitFor("Update the docs")
    box.performTextInput("my own message")
    compose.onNode(hasText("Update the docs")).performClick()
    rig.waitFor("Editing a queued message")
    box.assert(hasText("Update the docs"))
    box.performTextReplacement("Update the README")
    tap("Save")
    assertEquals("Update the README", awaitSent("queued-run.edit").string("text"))
    rig.waitFor("Update the README")
    box.assert(hasText("my own message"))
  }

  @Test
  fun queuedModelAndOptionsSaveTogetherWithoutSwitchingTheThread() {
    rig.world.codexCapabilities = Json.parseToJsonElement("""{"optionDescriptors":[{"id":"fast","label":"Fast","type":"boolean"}]}""").jsonObject
    open()
    rig.host.onCall("server.getConfig") {
      val config = rig.world.config().toString().replace("\"slug\":\"gpt-5.3\"", "\"slug\":\"gpt-5.3\",\"capabilities\":${rig.world.codexCapabilities}")
      Reply.Success(Json.parseToJsonElement(config))
    }
    rig.world.work(thread)
    rig.world.queue(thread, listOf("Update the docs"), paused = false)
    rig.waitFor("Update the docs")
    box.performTextInput("Keep my draft")
    compose.onNode(hasText("Update the docs")).performClick()
    rig.waitFor("Editing a queued message")
    val original = hasContentDescription("Model, GPT-5.4", ignoreCase = true)
    compose.onNode(original).performClick()
    rig.waitFor { shown(hasText("GPT-5.3") and isEnabled()) }
    compose.onNode(hasText("GPT-5.3")).performClick()
    rig.waitFor { shown(hasContentDescription("Model, GPT-5.3", ignoreCase = true)) }
    compose.onNode(hasContentDescription(PickerWords.OPTIONS)).performClick()
    compose.onNodeWithText("Fast mode").performClick()
    rig.waitFor { has("Model, GPT-5.3, Fast mode, higher usage") }
    tap(PickerWords.CLOSE)
    rig.waitFor { !rig.shows(PickerWords.PERMISSIONS) }
    box.performTextReplacement("Update the README")
    tap("Save")
    val change = awaitSent("queued-run.edit")
    assertEquals("Update the README", change.string("text"))
    assertEquals(Json.parseToJsonElement("""{"instanceId":"codex","model":"gpt-5.3","options":[{"id":"fast","value":true}]}"""), change["modelSelection"])
    rig.waitFor { shown(original) }
    box.assert(hasText("Keep my draft"))
    assertTrue(sent("thread.model-selection.set").isEmpty())
  }

  @Test
  fun offlineEditsStayInTheBoxUntilTheUserSavesAfterReconnecting() {
    open()
    rig.world.work(thread)
    rig.world.queue(thread, listOf("Update the docs"), paused = false)
    rig.waitFor("Update the docs")
    compose.onNode(hasText("Update the docs")).performClick()
    rig.waitFor("Editing a queued message")
    box.performTextReplacement("Update the README")
    rig.host.refuseUpgrades = 503
    rig.host.killAll()
    rig.waitFor("Offline. Reconnect to save this edit.")
    compose.onNode(hasContentDescription("Save")).assertIsNotEnabled()
    box.assert(hasText("Update the README"))
    rig.host.refuseUpgrades = null
    rig.core.network(dev.deepu.fast.core.runtime.NetworkEvent.Available)
    rig.waitFor("Editing a queued message")
    assertTrue(sent("queued-run.edit").isEmpty())
    tap("Save")
    assertEquals("Update the README", awaitSent("queued-run.edit").string("text"))
  }

  @Test
  fun aMessageTheAgentTakesWhileItIsRewrittenSaysSoAndKeepsTheWords() {
    open()
    rig.world.work(thread)
    rig.world.queue(thread, listOf("Update the docs"), paused = false)
    rig.waitFor("Update the docs")
    compose.onNode(hasText("Update the docs")).performClick()
    rig.waitFor("Editing a queued message")
    box.performTextReplacement("Update the README first")
    rig.world.elsewhere(thread, "queued-message.promote-to-steer", "queuedRunId" to "$thread-run-6", "targetRunId" to "$thread-run-5")
    rig.waitFor("This message no longer waits. Your words are kept here.")
    box.assert(hasText("Update the README first"))
    tap("Send to the agent now")
    assertEquals("Update the README first", awaitSent("message.dispatch").string("text"))
    rig.waitFor { !rig.shows("This message no longer waits. Your words are kept here.") }
  }

  @Test
  fun aTakenRewriteQueuesWithoutDecidingOnAnApproval() = sendTakenLater {
    rig.world.ask(thread, listOf("rq" to "Run the build?"), sameRun = true)
    rig.waitFor("Run the build?")
  }

  @Test
  fun aTakenRewriteQueuesWithoutAnsweringAQuestion() = sendTakenLater {
    rig.world.stopped(thread)
    rig.world.askOne(thread, "rq", "Which branch?")
    rig.waitFor("Which branch?")
  }

  @Test
  fun aTakenRewriteRespectsTheQueuePreference() = sendTakenLater {
    rig.core.followUp(dev.deepu.fast.core.present.FollowUp.Queue)
  }

  private fun sendTakenLater(change: () -> Unit) {
    open()
    rig.world.work(thread)
    rig.world.queue(thread, listOf("Original"), paused = false)
    rig.waitFor("Original")
    compose.onNode(hasText("Original")).performClick()
    rig.waitFor("Editing a queued message")
    box.performTextReplacement("Rewritten")
    rig.world.elsewhere(thread, "queued-run.cancel", "runId" to "$thread-run-6")
    rig.waitFor("This message no longer waits. Your words are kept here.")
    change()
    tap("Send later")
    val message = awaitSent("message.dispatch")
    assertEquals("Rewritten", message.string("text"))
    assertEquals("queue_after_active", (message["dispatchMode"] as JsonObject).string("type"))
    assertTrue(sent("runtime-request.respond").isEmpty())
  }

  @Test
  fun aRowHeldByItsHandleMovesInTheQueue() {
    open()
    rig.world.work(thread)
    rig.world.queue(thread, listOf("first", "second", "third"), paused = false)
    rig.waitFor("third")
    val row = top(hasText("second")) - top(hasText("first"))
    compose.onAllNodes(hasContentDescription("Reorder"))[2].performTouchInput {
      down(center)
      repeat(10) { moveBy(Offset(0f, -row * 2.4f / 10)) }
      up()
    }
    compose.waitForIdle()
    assertTrue("it stays where it was dropped", top(hasText("third")) < top(hasText("first")))
    val moved = awaitSent("queued-run.reorder")
    assertEquals(listOf("$thread-run-8", "$thread-run-6"), listOf(moved.string("runId"), moved.string("beforeRunId")))
    rig.waitFor { top(hasText("third")) < top(hasText("first")) }
  }

  @Test
  fun whatRunsIsListedOverTheBoxAndASubagentOpens() {
    open()
    rig.world.work(thread)
    rig.world.subagent(thread, "Check the tablet", child = "thread-4")
    rig.waitFor("Check the tablet")
    compose.onAllNodes(hasText("Check the tablet") and hasClickAction()).onLast().performClick()
    rig.waitFor("Running now")
    compose.onAllNodes(hasText("Check the tablet") and hasClickAction()).onLast().performClick()
    rig.waitFor("Keep drafts")
  }

  @Test
  @Config(qualifiers = "w320dp-h640dp-xhdpi")
  fun runningAgentsOnCompactPhone() = checkRunningAgents(20, dark = true)

  @Test
  @Config(qualifiers = "w412dp-h892dp-xhdpi")
  fun runningAgentsOnWidePhone() = checkRunningAgents(25, dark = false)

  private fun checkRunningAgents(count: Int, dark: Boolean) {
    open(dark)
    val density = compose.activity.resources.displayMetrics.density
    val window = compose.activity.window.decorView
    compose.runOnUiThread {
      val bars = WindowInsetsCompat.Type.statusBars()
      val insets = WindowInsetsCompat.Builder().setInsets(bars, Insets.of(0, (44 * density).toInt(), 0, 0)).setVisible(bars, true).build()
      ViewCompat.dispatchApplyWindowInsets(compose.activity.findViewById<View>(android.R.id.content), insets)
    }
    fun label(index: Int) = "Agent $index: Check scrolling on a long conversation"
    rig.world.work(thread)
    for (index in 1..count) rig.world.subagent(thread, label(index), child = "child-$index")
    rig.waitFor("$count subagents")
    compose.onNode(hasText("$count subagents") and hasClickAction()).performClick()
    rig.waitFor("Running now")
    val sheet = SemanticsMatcher.keyIsDefined(SemanticsActions.Dismiss)
    val bounds = compose.onNode(sheet).fetchSemanticsNode().boundsInWindow
    assertTrue(bounds.top >= (44 + 24) * density)
    assertTrue(bounds.height <= window.height * 0.78f)
    val header = compose.onNodeWithText("Running now")
    val top = header.fetchSemanticsNode().boundsInWindow.top
    val inside = hasAnyAncestor(sheet)
    val title = compose.onNode(hasText(label(1)) and inside, useUnmergedTree = true).fetchSemanticsNode().boundsInWindow
    assertTrue(title.width >= window.width * 0.60f)
    val stops = compose.onAllNodes(hasContentDescription("Stop agent") and inside).fetchSemanticsNodes()
    assertTrue(stops.size in 1 until count)
    assertTrue(stops.first().boundsInWindow.width / density in 44f..48f)
    if (folder != null) picture("running-$count-$dark")
    compose.onNode(hasScrollToIndexAction() and inside).performScrollToIndex(count - 1)
    compose.onNode(hasText(label(count)) and inside).assertIsDisplayed()
    assertEquals(top, header.assertIsDisplayed().fetchSemanticsNode().boundsInWindow.top)
    compose.onNode(hasContentDescription("Close") and inside).performClick()
    header.assertDoesNotExist()
  }

  @Test
  fun aDevServerLeftBehindIsNamedAndStopped() {
    open()
    rig.world.background(thread, "command", description = "Dev server :5173")
    rig.waitFor("Still running")
    assertTrue(rig.shows("Dev server :5173"))
    tap("Stop all")
    awaitSent("run.interrupt")
    rig.waitFor { !rig.shows("Still running") }
  }

  @Test
  fun theBoxTheCardAndStopStayOnTheScreenOverTheKeyboard() {
    open()
    rig.world.ask(thread, listOf("rq" to (1..40).joinToString("\n") { "line $it of a long command" }))
    rig.waitFor("Allow once")
    raiseKeyboard()
    compose.waitForIdle()
    val screen = compose.activity.resources.displayMetrics
    val free = screen.heightPixels - 330 * screen.density
    for (part in listOf(hasTestTag(TEXT_BOX), hasContentDescription("Stop"), hasText("Allow once"), hasText("Decline"))) {
      val bounds = compose.onNode(part).fetchSemanticsNode().boundsInRoot
      assertTrue("$bounds of $free", bounds.top >= 0 && bounds.bottom <= free && bounds.height > 0)
    }
  }

  @Test fun shots() = shoot("light", dark = false)

  @Test fun shotsDark() = shoot("dark", dark = true)

  @Test
  @Config(sdk = [34], qualifiers = "w393dp-h852dp-xhdpi", fontScale = 1.6f)
  fun shotsLargeText() = shoot("light-large", dark = false)

  @Test
  @Config(sdk = [34], qualifiers = "w393dp-h852dp-xhdpi", fontScale = 1.6f)
  fun shotsDarkLargeText() = shoot("dark-large", dark = true)

  private val folder = System.getenv("SHOTS")?.let(::File)

  private fun picture(name: String) {
    compose.waitForIdle()
    compose.runOnIdle {
      val window = compose.activity.window.decorView
      val bitmap = Bitmap.createBitmap(window.width, window.height, Bitmap.Config.ARGB_8888)
      window.draw(Canvas(bitmap))
      File(folder, "$name.png").outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
    }
  }

  private fun shoot(look: String, dark: Boolean) {
    assumeTrue("SHOTS names the folder for the pictures", folder != null)
    fun shot(name: String) = picture("$name-$look")
    open(dark)
    shot("01-idle")
    rig.world.work(thread)
    rig.waitFor { has("Stop") }
    shot("02-working")
    rig.world.subagent(thread, "Check the tablet", child = "thread-4")
    rig.waitFor("Check the tablet")
    raiseKeyboard()
    box.performTextInput("Also look at the header, it jumps too when the keyboard opens")
    shot("03-typing-while-it-works")
    rig.world.queue(thread, listOf("Update the docs", "Then run the whole test suite and tell me what fails", "Open a pull request"), paused = false)
    rig.waitFor("Open a pull request")
    shot("04-queue-over-the-keyboard")
    compose.onNode(hasText("Update the docs")).performClick()
    rig.waitFor("Editing a queued message")
    shot("05-editing-a-queued-message")
    rig.world.elsewhere(thread, "queued-message.promote-to-steer", "queuedRunId" to "$thread-run-6", "targetRunId" to "$thread-run-5")
    rig.waitFor("This message no longer waits. Your words are kept here.")
    shot("06-taken-while-editing")
    tap("Discard")
    compose.onAllNodes(hasText("Check the tablet") and hasClickAction()).onLast().performClick()
    rig.waitFor("Running now")
    shot("07-what-runs")
    compose.activityRule.scenario.onActivity { it.onBackPressedDispatcher.onBackPressed() }
    box.performTextReplacement("")
    rig.world.stopSlowly(thread)
    tap("Stop")
    rig.waitFor { has("Stopping") }
    shot("08-stopping")
    rig.world.stopped(thread)
    rig.waitFor("Resume")
    shot("09-queue-held")
  }

  @Test fun shotsOfCards() = shootCards("light", dark = false)

  @Test fun shotsOfCardsDark() = shootCards("dark", dark = true)

  @Test
  @Config(sdk = [34], qualifiers = "w393dp-h852dp-xhdpi", fontScale = 1.6f)
  fun shotsOfCardsLargeText() = shootCards("light-large", dark = false)

  private fun shootCards(look: String, dark: Boolean) {
    assumeTrue("SHOTS names the folder for the pictures", folder != null)
    fun shot(name: String) = picture("$name-$look")
    open(dark)
    rig.world.ask(thread, listOf("rq" to "Run rm -rf build && ./gradlew assembleRelease?"), feedback = true)
    rig.waitFor("Type to decline and redirect")
    shot("10-approval")
    raiseKeyboard()
    box.performTextInput("Use the clean task")
    shot("11-approval-typed")
    box.performTextReplacement("")
    rig.world.resolve(thread, "rq")
    rig.world.complete(thread)
    rig.world.askOne(thread, "q1", "Which branch should the release come from?")
    rig.waitFor("Type your answer")
    shot("12-question-over-the-keyboard")
    box.performTextInput("release/2.1")
    shot("13-question-typed")
    rig.world.resolve(thread, "q1")
    rig.world.complete(thread)
    box.performTextReplacement("")
    rig.world.background(thread, "command", description = "Dev server :5173")
    rig.waitFor("Still running")
    shot("14-still-running")
  }
}
