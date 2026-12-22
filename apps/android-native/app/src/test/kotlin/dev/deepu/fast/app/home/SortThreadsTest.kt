package dev.deepu.fast.app.home

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.RenderNode
import androidx.activity.ComponentActivity
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.layout.layout
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.SemanticsNodeInteraction
import androidx.compose.ui.test.TouchInjectionScope
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasScrollToIndexAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.longClick
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipeDown
import androidx.compose.ui.test.swipeUp
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import dev.deepu.fast.app.AppRig
import dev.deepu.fast.app.theme.FastThemeProvider
import dev.deepu.fast.app.theme.LightTheme
import dev.deepu.fast.core.present.RowStatus
import dev.deepu.fast.core.present.ThreadListSection
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** Sorting threads by swipe, by the menu of a row and from the open thread, on the whole app. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "w393dp-h852dp-xhdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class SortThreadsTest {
  @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

  @get:Rule val app = AppRig(compose)

  private fun row(title: String): SemanticsNodeInteraction = compose.onNode(hasText(title))

  private fun top(title: String) = row(title).fetchSemanticsNode().boundsInRoot.top

  private fun start(dark: Boolean = false) {
    app.pair(TITLE)
    app.show(dark)
    app.waitFor(TITLE)
  }

  private fun TouchInjectionScope.drag(dx: Float) {
    down(center)
    repeat(10) { moveBy(Offset(dx / 10, 0f)) }
  }

  @Test
  fun aLongSwipeLeftSettlesAndUndoBringsItBack() {
    start()
    val order = app.core.threads.value.rows.map { it.ref }
    row(TITLE).performTouchInput {
      drag(-width * 0.6f)
      up()
    }
    app.waitFor("Settled “$TITLE”")
    app.waitFor { !app.shows(TITLE) }
    app.waitFor { app.committed() == listOf("thread.settle") }
    row("Undo").performClick()
    app.waitFor { app.shows(TITLE) && app.committed().lastOrNull() == "thread.unsettle" }
    compose.waitForIdle()
    assertEquals(order, app.core.threads.value.rows.map { it.ref })
    assertFalse(app.shows("Settled “$TITLE”"))
  }

  @Test
  fun theColorShowsWhereTheRowWasAndNotOnTheRow() {
    start()
    val bounds = row(TITLE).fetchSemanticsNode().boundsInWindow
    row(TITLE).performTouchInput { drag(-width * 0.55f) }
    val screen = save(null)
    val y = (bounds.top + bounds.height / 4).toInt()
    val done = LightTheme.colors.statusDone.toArgb()
    assertEquals(done, screen.getPixel((bounds.right - bounds.width * 0.1f).toInt(), y))
    assertEquals(done, screen.getPixel((bounds.right - bounds.width * 0.4f).toInt(), y))
    assertTrue((0 until (bounds.width * 0.4f).toInt()).none { screen.getPixel(bounds.left.toInt() + it, y) == done })
  }

  @Test
  fun aShortOrSlantedDragDoesNothingAndATapStillOpens() {
    start()
    val before = row(TITLE).fetchSemanticsNode().boundsInRoot
    row(TITLE).performTouchInput {
      drag(-60.dp.toPx())
      advanceEventTime(500)
      up()
    }
    compose.waitForIdle()
    row(TITLE).performTouchInput {
      down(center)
      repeat(10) { moveBy(Offset(-width * 0.05f, -width * 0.05f)) }
      up()
    }
    compose.waitForIdle()
    assertEquals(emptyList<String>(), app.committed())
    assertTrue(app.core.actions.value.actions.isEmpty())
    compose.onNode(hasScrollToIndexAction()).performTouchInput { swipeDown() }
    compose.waitForIdle()
    assertEquals(before, row(TITLE).fetchSemanticsNode().boundsInRoot)
    row(TITLE).performClick()
    app.waitFor { compose.onAllNodes(hasContentDescription("Thread actions")).fetchSemanticsNodes().isNotEmpty() }
  }

  @Test
  fun nothingMovesUnderAFingerUntilItLetsGo() {
    start()
    val other = app.refOf(OTHER)
    row(TITLE).performTouchInput { drag(-60.dp.toPx()) }
    compose.waitForIdle()
    val at = top(TITLE)
    app.world.elsewhere(other.threadId.value, "thread.pin", "orderKey" to "n")
    app.waitFor { app.core.threads.value.rowOf(other)?.section == ThreadListSection.Pinned }
    compose.waitForIdle()
    assertEquals(at, top(TITLE))
    assertTrue("the other row stays where it was", top(OTHER) > at)
    row(TITLE).performTouchInput {
      advanceEventTime(500)
      up()
    }
    app.waitFor { top(OTHER) < top(TITLE) }
  }

  @Test
  fun swipingRightAsksHowLongAndTheRowSleeps() {
    start()
    row(TITLE).performTouchInput {
      drag(width * 0.6f)
      up()
    }
    app.waitFor("Until I wake it")
    row("Tomorrow").performClick()
    app.waitFor { !app.shows(TITLE) && app.committed() == listOf("thread.snooze") }
    assertTrue(compose.onAllNodes(hasText("Snoozed “$TITLE” until", substring = true)).fetchSemanticsNodes().isNotEmpty())
    row("Snoozed").performClick()
    app.waitFor(TITLE)
    row(TITLE).performTouchInput {
      drag(-width * 0.6f)
      up()
    }
    app.waitFor { app.committed().lastOrNull() == "thread.unsnooze" && app.shows("Woke “$TITLE”") }
  }

  @Test
  fun aThreadThatAsksStaysAndTheNoteSaysWhy() {
    start()
    val ref = app.refOf(TITLE)
    app.world.ask(ref.threadId.value, listOf("req-1" to "Run rm -rf build?"))
    app.waitFor("Approval")
    row(TITLE).performTouchInput {
      drag(-width * 0.6f)
      up()
    }
    app.waitFor("Couldn't settle “$TITLE”. It is waiting for your answer.")
    assertTrue(app.shows(TITLE))
    assertEquals(emptyList<String>(), app.committed())
    assertFalse(app.shows("Undo") || app.shows("Retry"))
  }

  @Test
  fun theOpenThreadOffersTheSameAndGoesBackToTheListWithUndo() {
    start()
    row(TITLE).performClick()
    app.waitFor { compose.onAllNodes(hasContentDescription("Thread actions")).fetchSemanticsNodes().isNotEmpty() }
    for (gone in listOf("Files", "Git", "Terminal")) assertTrue(compose.onAllNodes(hasContentDescription(gone)).fetchSemanticsNodes().isEmpty())
    compose.onNode(hasContentDescription("Thread actions")).performClick()
    app.waitFor("Files")
    assertTrue("Files comes first", listOf("Pin", "Settle", "Rename", "Delete…").all { top("Files") < top(it) })
    assertFalse(app.shows("Git") || app.shows("Terminal"))
    row("Pin").performClick()
    app.waitFor("Pinned “$TITLE”")
    assertTrue(compose.onAllNodes(hasContentDescription("Thread actions")).fetchSemanticsNodes().isNotEmpty())
    compose.onNode(hasContentDescription("Thread actions")).performClick()
    row("Settle").performClick()
    app.waitFor("Settled “$TITLE”")
    assertTrue(compose.onAllNodes(hasContentDescription("New thread")).fetchSemanticsNodes().isNotEmpty())
    row("Undo").performClick()
    app.waitFor { app.core.threads.value.rowOf(app.refOf(TITLE))?.section == ThreadListSection.Pinned }
  }

  @Test
  fun aScreenReaderCanDoWhatASwipeDoes() {
    start()
    val actions = row(TITLE).fetchSemanticsNode().config
    assertEquals(listOf("Settle", "Pin"), actions.getOrNull(SemanticsActions.CustomActions)?.map { it.label })
    assertTrue(actions.contains(SemanticsActions.OnClick))
    compose.runOnIdle { actions[SemanticsActions.CustomActions].first().action() }
    app.waitFor("Settled “$TITLE”")
  }

  @Test
  @Config(sdk = [34], qualifiers = "w393dp-h420dp-xhdpi")
  fun theBarShrinksOnTheWayDownAndGrowsOnTheWayUp() {
    start()
    fun bar() = compose.onNode(hasContentDescription("Chats")).fetchSemanticsNode().boundsInRoot.height
    val full = bar()
    val list = compose.onNode(hasScrollToIndexAction())
    list.performTouchInput { swipeUp(startY = centerY) }
    compose.waitForIdle()
    val small = bar()
    shots?.let { save(File(it, "10-small-bar.png")) }
    list.performTouchInput { swipeDown(endY = centerY) }
    compose.waitForIdle()
    assertTrue("$small of $full", small < full)
    assertEquals(full, bar())
  }

  @Test
  fun aFrameOfADragMovesTheRowWithoutDrawingItAgain() {
    val ref = app.pair(TITLE)
    val row = app.core.threads.value.rowOf(ref)!!
    val swipes = RowSwipes(app.core, ShownThreads(app.core.threads)) { _, _, _ -> }
    var composed = 0
    var measured = 0
    var recorded = 0
    var behind = 0
    compose.setContent {
      FastThemeProvider {
        composed++
        Spacer(
          Modifier.testTag("row").fillMaxWidth().height(64.dp).drawBehind { behind++ }.swipes(row, swipes)
            .layout { measurable, constraints ->
              measured++
              measurable.measure(constraints).run { layout(width, height) { place(0, 0) } }
            }
            .drawBehind { recorded++ }
        )
      }
    }
    fun costs() = listOf(composed, measured, recorded).also { compose.waitForIdle() }
    fun draw() =
      compose.runOnIdle {
        val window = compose.activity.window.decorView
        val frame = RenderNode("frame").apply { setPosition(0, 0, window.width, window.height) }
        window.draw(frame.beginRecording())
        frame.endRecording()
      }
    val held = compose.onNodeWithTag("row")
    held.performTouchInput { drag(-40.dp.toPx()) }
    draw()
    val before = costs()
    val frames = behind
    repeat(20) {
      held.performTouchInput { moveBy(Offset(-6.dp.toPx(), 0f)) }
      draw()
    }
    assertEquals(before, costs())
    assertEquals(20, behind - frames)
  }

  private fun assertTheListGoesOn() {
    val other = app.refOf(OTHER)
    assertTrue(app.shows(OTHER))
    app.world.elsewhere(other.threadId.value, "thread.metadata.update", "title" to "Named on the desktop")
    app.waitFor("Named on the desktop")
  }

  @Test
  fun aRowTakenAgainWhileItSpringsBackAndThenGoneLetsTheListGoOn() {
    start()
    val ref = app.refOf(TITLE)
    compose.mainClock.autoAdvance = false
    row(TITLE).performTouchInput {
      drag(-60.dp.toPx())
      advanceEventTime(500)
      up()
    }
    compose.mainClock.advanceTimeBy(48)
    app.world.elsewhere(ref.threadId.value, "thread.archive")
    app.waitForCore { app.core.threads.value.rowOf(ref) == null }
    assertTrue("the row is still held", app.shows(TITLE))
    row(TITLE).performTouchInput {
      drag(-60.dp.toPx())
      up()
    }
    compose.mainClock.autoAdvance = true
    app.waitFor { !app.shows(TITLE) }
    assertTheListGoesOn()
  }

  private fun letGoOfARowThatThenSpringsBack() {
    compose.mainClock.autoAdvance = false
    row(TITLE).performTouchInput {
      drag(-60.dp.toPx())
      advanceEventTime(500)
      up()
    }
    compose.mainClock.advanceTimeBy(48)
  }

  private fun swipeAwayWhileTheListStandsStill(title: String) {
    val ref = app.refOf(title)
    val shown = app.core.threads.value.rowOf(ref)
    app.world.work(ref.threadId.value)
    app.world.complete(ref.threadId.value)
    app.waitForCore { app.core.threads.value.rowOf(ref).let { it != shown && it?.status == RowStatus.Done } }
    row(title).performTouchInput {
      drag(-width * 0.6f)
      up()
    }
    compose.mainClock.autoAdvance = true
  }

  @Test
  fun aRowTakenAgainWhileItSpringsBackCountsAsItIsShown() {
    start()
    letGoOfARowThatThenSpringsBack()
    swipeAwayWhileTheListStandsStill(TITLE)
    app.waitFor("Couldn't settle “$TITLE”. It changed meanwhile.")
    assertTrue(app.shows(TITLE))
    assertEquals(emptyList<String>(), app.committed())
    assertTheListGoesOn()
  }

  @Test
  fun anotherRowThatChangedWhileTheListStandsStillIsNotPutAway() {
    start()
    letGoOfARowThatThenSpringsBack()
    swipeAwayWhileTheListStandsStill(OTHER)
    compose.waitForIdle()
    assertEquals(emptyList<String>(), app.committed())
    assertTheListGoesOn()
  }

  @Test
  fun aThreadWithAQuestionTheAgentWentOnWithoutIsSettledAfterOneLine() {
    start()
    val ref = app.refOf(TITLE)
    app.world.askQuestions(ref.threadId.value, listOf("req-1" to "Which"), blocks = false)
    app.waitFor { app.core.choices(ref)?.leadStakes?.isNotEmpty() == true }
    row(TITLE).performTouchInput {
      drag(-width * 0.6f)
      up()
    }
    app.waitFor("Its question to you stays unanswered.")
    assertEquals(emptyList<String>(), app.committed())
    row("Settle").performClick()
    app.waitFor { app.committed() == listOf("thread.settle") }
  }

  @Test
  fun deleteSaysWhatGoesWithItAlsoWhenTheListKnowsOfNone() {
    start()
    row(TITLE).performTouchInput { longClick() }
    row("Delete…").performClick()
    app.waitFor("Any side chats and subagents go with it, archived ones too.")
    assertFalse(app.shows("Work still running stops."))
  }

  @Test
  fun aSidewaysDragOnARowThatIsGoneDoesNotOpenIt() {
    val ref = app.pair(TITLE)
    val row = app.core.threads.value.rowOf(ref)!!
    val swipes = RowSwipes(app.core, ShownThreads(app.core.threads)) { _, _, _ -> }
    var opened = 0
    compose.setContent { FastThemeProvider { Spacer(Modifier.testTag("row").fillMaxWidth().height(64.dp).clickable { opened++ }.swipes(row, swipes)) } }
    compose.onNodeWithTag("row").performClick()
    assertEquals(1, opened)
    app.world.elsewhere(ref.threadId.value, "thread.archive")
    app.waitFor { app.core.choices(ref) == null }
    compose.onNodeWithTag("row").performTouchInput {
      drag(-width * 0.3f)
      up()
    }
    compose.waitForIdle()
    assertEquals(1, opened)
  }

  @Test
  fun aTouchAndroidTakesAwayDoesNothingAndLetsTheListGoOn() {
    start()
    for (dx in listOf(-0.6f, 0.6f)) {
      row(TITLE).performTouchInput {
        drag(width * dx)
        cancel()
      }
      compose.waitForIdle()
    }
    assertTrue(app.core.actions.value.actions.isEmpty() && app.core.actions.value.done == null)
    assertFalse(app.shows("Until I wake it"))
    assertEquals(emptyList<String>(), app.committed())
    assertTheListGoesOn()
  }

  @Test
  fun leavingTheAppInTheMiddleOfADragDoesNothingAndLetsTheListGoOn() {
    start()
    val before = row(TITLE).fetchSemanticsNode().boundsInRoot
    row(TITLE).performTouchInput { drag(-width * 0.6f) }
    compose.activityRule.scenario.moveToState(Lifecycle.State.CREATED)
    compose.activityRule.scenario.moveToState(Lifecycle.State.RESUMED)
    compose.waitForIdle()
    row(TITLE).performTouchInput { up() }
    compose.waitForIdle()
    assertEquals(emptyList<String>(), app.committed())
    assertTrue(app.core.actions.value.done == null)
    assertEquals(before, row(TITLE).fetchSemanticsNode().boundsInRoot)
    assertTheListGoesOn()
  }

  @Test
  fun aSwipeDoesNotPutAwayWhatCameUnderTheFinger() {
    start()
    val ref = app.refOf(TITLE)
    row(TITLE).performTouchInput { drag(-width * 0.6f) }
    app.world.askQuestions(ref.threadId.value, listOf("req-1" to "Which"))
    app.waitFor { app.core.threads.value.rowOf(ref)?.status != RowStatus.Idle && app.core.choices(ref)?.leadBlock != null }
    row(TITLE).performTouchInput { up() }
    app.waitFor("Couldn't settle “$TITLE”. It changed meanwhile.")
    assertTrue(app.shows(TITLE))
    assertFalse(app.shows("Undo") || app.shows("Retry"))
    assertEquals(emptyList<String>(), app.committed())
  }

  @Test
  fun aSnoozeTimePickedAfterAGuestWroteIsDropped() {
    start()
    val ref = app.refOf(TITLE)
    row(TITLE).performTouchInput {
      drag(width * 0.6f)
      up()
    }
    app.waitFor("Until I wake it")
    app.world.shareWithGuest(ref.threadId.value, messages = 1)
    app.waitFor { app.core.choices(ref)?.snoozeBlock != null }
    row("Tomorrow").performClick()
    app.waitFor("Couldn't snooze “$TITLE”. It changed meanwhile.")
    assertTrue(app.shows(TITLE))
    assertEquals(emptyList<String>(), app.committed())
  }

  @Test
  fun settlingAThreadAGuestWaitsInSaysSoFirst() {
    start()
    val ref = app.refOf(TITLE)
    app.world.shareWithGuest(ref.threadId.value, messages = 1)
    app.waitFor { app.core.choices(ref)?.leadStakes?.isNotEmpty() == true }
    row(TITLE).performTouchInput {
      drag(-width * 0.6f)
      up()
    }
    app.waitFor("Its guest's message stays unanswered.")
    assertEquals(emptyList<String>(), app.committed())
    row("Settle").performClick()
    app.waitFor("Settled “$TITLE”")
    app.waitFor { app.committed() == listOf("thread.settle") }
  }

  @Test
  fun archiveAsksOnlyWhenItEndsSomethingAndDeleteNamesWhatGoes() {
    start()
    val ref = app.refOf(TITLE)
    app.world.background(ref.threadId.value, "command")
    app.world.shareWithGuest(ref.threadId.value, messages = 1)
    app.world.nest(app.refOf(OTHER).threadId.value, ref.threadId.value, sideChat = true)
    app.waitFor { app.shows(TITLE) && app.core.choices(ref)?.let { it.archiveStakes.size + it.deleteStakes.size } == 3 }
    row(TITLE).performTouchInput { longClick() }
    row("Delete…").performClick()
    for (line in listOf("The host deletes it for good.", "Any side chats and subagents go with it, archived ones too.", "Work still running stops.")) app.waitFor(line)
    row("Cancel").performClick()
    row(TITLE).performTouchInput { longClick() }
    row("Archive…").performClick()
    app.waitFor("Its background work stops.")
    assertTrue(app.shows("Its guest link stops working."))
    assertTrue(app.shows("Undo brings back the thread, not these."))
    assertEquals(emptyList<String>(), app.committed())
    row("Archive").performClick()
    app.waitFor("Archived “$TITLE”")
  }

  @Test
  fun aMenuWhoseThreadIsGoneCloses() {
    start()
    val ref = app.refOf(TITLE)
    row(TITLE).performTouchInput { longClick() }
    app.waitFor("Delete…")
    app.world.elsewhere(ref.threadId.value, "thread.archive")
    app.waitFor { !app.shows("Delete…") && !app.shows(TITLE) }
    app.world.elsewhere(ref.threadId.value, "thread.unarchive")
    app.waitFor(TITLE)
    compose.waitForIdle()
    assertFalse(app.shows("Delete…"))
  }

  @Test
  @Config(sdk = [34], qualifiers = "w393dp-h852dp-xhdpi")
  fun shotsOfWhatIsSaidFirst() = shootWarnings("light", dark = false)

  @Test
  @Config(sdk = [34], qualifiers = "w393dp-h852dp-xhdpi", fontScale = 1.6f)
  fun shotsOfWhatIsSaidFirstDarkLargeText() = shootWarnings("dark-large", dark = true)

  private fun shootWarnings(look: String, dark: Boolean) {
    start(dark)
    val ref = app.refOf(TITLE)
    fun shot(name: String) {
      compose.waitForIdle()
      shots?.let { save(File(it, "$name-$look.png")) }
    }
    fun leave() {
      row("Cancel").performClick()
      compose.waitForIdle()
    }
    fun menu(entry: String) {
      row(TITLE).performTouchInput { longClick() }
      app.waitFor("Delete…")
      row(entry).performClick()
    }
    app.world.background(ref.threadId.value, "command")
    app.world.shareWithGuest(ref.threadId.value, messages = 1)
    app.world.nest(app.refOf(OTHER).threadId.value, ref.threadId.value, sideChat = true)
    app.world.askQuestions(ref.threadId.value, listOf("req-0" to "Which"), blocks = false)
    app.waitFor { app.core.choices(ref)?.let { it.archiveStakes.size + it.deleteStakes.size + it.leadStakes.size } == 7 }
    row(TITLE).performTouchInput { longClick() }
    app.waitFor("Delete…")
    shot("11-menu-asks-first")
    row("Settle…").performClick()
    shot("12-settle-says-first")
    leave()
    menu("Archive…")
    shot("13-archive-says-first")
    leave()
    menu("Delete…")
    shot("14-delete-says-what-goes")
    leave()
    row(TITLE).performTouchInput {
      drag(width * 0.6f)
      up()
    }
    app.waitFor("Couldn't snooze “$TITLE”. A guest's message is waiting for you.")
    shot("15-guest-waits")
    app.world.shareWithGuest(ref.threadId.value, messages = 0)
    app.world.askQuestions(ref.threadId.value, listOf("req-1" to "Which"))
    app.waitFor { app.core.choices(ref)?.let { it.snoozeHides && it.snoozeBlock == null } == true }
    row(TITLE).performTouchInput {
      drag(width * 0.6f)
      up()
    }
    app.waitFor("What it asks of you stays out of sight until then.")
    shot("16-snooze-says-first")
    app.world.shareWithGuest(ref.threadId.value, messages = 1)
    app.waitFor { app.core.choices(ref)?.snoozeBlock != null }
    row("Tomorrow").performClick()
    app.waitFor("Couldn't snooze “$TITLE”. It changed meanwhile.")
    shot("17-changed-meanwhile")
  }

  @Test fun shots() = shoot("light", dark = false)

  @Test fun shotsDark() = shoot("dark", dark = true)

  @Test
  @Config(sdk = [34], qualifiers = "w393dp-h852dp-xhdpi", fontScale = 1.6f)
  fun shotsLargeText() = shoot("light-large", dark = false)

  @Test
  @Config(sdk = [34], qualifiers = "w393dp-h852dp-xhdpi", fontScale = 1.6f)
  fun shotsDarkLargeText() = shoot("dark-large", dark = true)

  private fun shoot(look: String, dark: Boolean) {
    start(dark)
    fun shot(name: String) {
      compose.waitForIdle()
      shots?.let { save(File(it, "$name-$look.png")) }
    }
    shot("1-list")
    row(TITLE).performTouchInput { drag(-width * 0.55f) }
    shot("2-swipe-settle")
    row(TITLE).performTouchInput {
      moveBy(Offset(width * 1.1f, 0f))
    }
    shot("3-swipe-snooze")
    row(TITLE).performTouchInput { up() }
    app.waitFor("Until I wake it")
    shot("4-snooze-times")
    compose.activityRule.scenario.onActivity { it.onBackPressedDispatcher.onBackPressed() }
    compose.waitForIdle()
    row(TITLE).performTouchInput { longClick() }
    app.waitFor("Delete…")
    shot("5-menu")
    row("Settle").performClick()
    app.waitFor("Settled “$TITLE”")
    shot("6-undo")
    row(OTHER).performClick()
    app.waitFor { compose.onAllNodes(hasContentDescription("Thread actions")).fetchSemanticsNodes().isNotEmpty() && !app.shows("Loading messages") }
    shot("7-thread")
    compose.onNode(hasContentDescription("Thread actions")).performClick()
    app.waitFor("Delete…")
    shot("8-thread-menu")
    row("Archive").performClick()
    app.waitFor("Archived “$OTHER”")
    compose.onNode(hasContentDescription("Archived threads")).performClick()
    app.waitFor("Archived threads · 1")
    shot("9-archived")
  }

  private val shots = System.getenv("SHOTS")?.let(::File)

  private fun save(file: File?): Bitmap =
    compose.runOnIdle {
      val window = compose.activity.window.decorView
      val bitmap = Bitmap.createBitmap(window.width, window.height, Bitmap.Config.ARGB_8888)
      window.draw(Canvas(bitmap))
      file?.outputStream()?.use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
      bitmap
    }

  private companion object {
    const val TITLE = "Fix scroll jump"
    const val OTHER = "Keep drafts"
  }
}
