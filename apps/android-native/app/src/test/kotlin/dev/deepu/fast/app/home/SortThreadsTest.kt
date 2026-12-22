package dev.deepu.fast.app.home

import android.graphics.Bitmap
import android.graphics.Canvas
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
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
import dev.deepu.fast.app.AppRig
import dev.deepu.fast.app.theme.FastThemeProvider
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
  fun theBarShrinksOnTheWayDownAndGrowsOnTheWayUp() {
    start()
    fun bar() = compose.onNode(hasContentDescription("Chats")).fetchSemanticsNode().boundsInRoot.height
    val full = bar()
    val list = compose.onNode(hasScrollToIndexAction())
    list.performTouchInput { swipeUp() }
    compose.waitForIdle()
    val small = bar()
    list.performTouchInput { swipeDown() }
    compose.waitForIdle()
    assertTrue("$small of $full", small < full)
    assertEquals(full, bar())
  }

  @Test
  fun aFrameOfADragOnlyMovesTheRow() {
    val ref = app.pair(TITLE)
    val row = app.core.threads.value.rowOf(ref)!!
    val swipes = RowSwipes(app.core, ShownThreads(app.core.threads)) {}
    var composed = 0
    var measured = 0
    var recorded = 0
    compose.setContent {
      FastThemeProvider {
        composed++
        Spacer(
          Modifier.testTag("row").fillMaxWidth().height(64.dp).swipes(row, swipes)
            .layout { measurable, constraints ->
              measured++
              measurable.measure(constraints).run { layout(width, height) { place(0, 0) } }
            }
            .drawBehind { recorded++ }
        )
      }
    }
    fun costs() = listOf(composed, measured, recorded).also { compose.waitForIdle() }
    fun draw() = save(null)
    val held = compose.onNodeWithTag("row")
    held.performTouchInput { drag(-40.dp.toPx()) }
    draw()
    val before = costs()
    repeat(20) {
      held.performTouchInput { moveBy(Offset(-6.dp.toPx(), 0f)) }
      draw()
    }
    assertEquals(before, costs())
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
    val folder = System.getenv("SHOTS")?.let(::File)
    start(dark)
    fun shot(name: String) {
      compose.waitForIdle()
      folder?.let { save(File(it, "$name-$look.png")) }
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
    app.waitFor { compose.onAllNodes(hasContentDescription("Thread actions")).fetchSemanticsNodes().isNotEmpty() }
    shot("7-thread")
    compose.onNode(hasContentDescription("Thread actions")).performClick()
    app.waitFor("Delete…")
    shot("8-thread-menu")
  }

  private fun save(file: File?) =
    compose.runOnIdle {
      val window = compose.activity.window.decorView
      val bitmap = Bitmap.createBitmap(window.width, window.height, Bitmap.Config.ARGB_8888)
      window.draw(Canvas(bitmap))
      file?.outputStream()?.use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
    }

  private companion object {
    const val TITLE = "Fix scroll jump"
    const val OTHER = "Keep drafts"
  }
}
