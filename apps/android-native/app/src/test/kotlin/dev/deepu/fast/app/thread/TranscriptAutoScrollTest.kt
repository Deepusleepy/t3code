package dev.deepu.fast.app.thread

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.click
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipeDown
import androidx.compose.ui.unit.dp
import dev.deepu.fast.app.theme.FastThemeProvider
import dev.deepu.fast.app.ui.AuthorLine
import dev.deepu.fast.app.ui.ProvideTicker
import dev.deepu.fast.app.ui.Reasoning
import dev.deepu.fast.app.ui.RunFold
import dev.deepu.fast.core.EnvironmentId
import dev.deepu.fast.core.ItemId
import dev.deepu.fast.core.MessageId
import dev.deepu.fast.core.RunId
import dev.deepu.fast.core.domain.TextChunks
import dev.deepu.fast.core.markdown.MdInline
import dev.deepu.fast.core.markdown.MdParagraph
import dev.deepu.fast.core.present.AssistantMessageRow
import dev.deepu.fast.core.present.Delivery
import dev.deepu.fast.core.present.FeedLabel
import dev.deepu.fast.core.present.FeedRow
import dev.deepu.fast.core.present.FoldKind
import dev.deepu.fast.core.present.NoticeLevel
import dev.deepu.fast.core.present.NoticeRow
import dev.deepu.fast.core.present.OlderHistory
import dev.deepu.fast.core.present.ReasoningRow
import dev.deepu.fast.core.present.RunFoldRow
import dev.deepu.fast.core.present.UserMessageRow
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "w412dp-h800dp-420dpi")
class TranscriptAutoScrollTest {
  @get:Rule val compose = createComposeRule()

  private fun notices(count: Int): List<FeedRow> =
    List(count) { NoticeRow("notice:$it", null, ItemId("$it"), NoticeLevel.Info, "Row $it with enough copy to fill a full line") }

  private fun streamingRow(id: String, text: String, blocksCount: Int = 1): AssistantMessageRow {
    val parts = List(blocksCount) { idx -> MdParagraph(MdInline(if (idx == blocksCount - 1) text else "Settled block $idx", emptyList())) }
    return AssistantMessageRow("assistant:$id", null, MessageId(id), TextChunks.of(text), parts, streaming = true)
  }

  @Test
  fun streamingGrowthStaysPinnedAtZeroDistanceAndTapNeverBreaksFollow() {
    var rows by mutableStateOf<List<FeedRow>>(notices(40) + streamingRow("a1", "Line 1"))
    lateinit var handle: TranscriptHandle
    compose.setContent {
      FastThemeProvider {
        val actions = remember { TranscriptActions({}, {}, {}, {}, {}, { _, _ -> }, EnvironmentId("env"), { Modifier }, { AuthorLine("", null) }) }
        handle = rememberTranscriptHandle()
        Transcript(rows, OlderHistory.None, emptySet(), actions, handle, Modifier.fillMaxWidth().height(420.dp))
      }
    }
    compose.waitForIdle()
    assertEquals(FollowMode.Following, handle.mode)
    assertEquals(0, handle.distanceFromBottomPx)
    assertFalse(handle.showScrollToEnd)

    compose.onRoot().performTouchInput { click() }
    compose.waitForIdle()
    assertEquals(FollowMode.Following, handle.mode)

    val lines = StringBuilder("Line 1")
    repeat(20) { step ->
      lines.append("\nStreamed line ${step + 2} with extra prose to wrap cleanly on mobile widths.")
      rows = notices(40) + streamingRow("a1", lines.toString())
      compose.waitForIdle()
      assertEquals("step $step broke FollowMode", FollowMode.Following, handle.mode)
      assertEquals("step $step drifted from bottom", 0, handle.distanceFromBottomPx)
      assertFalse("step $step flashed ScrollToEndButton", handle.showScrollToEnd)
    }
  }

  @Test
  fun upwardDragReleasesFollowHoldsReadingSpotAndRepinsNearBottom() {
    var rows by mutableStateOf<List<FeedRow>>(notices(80))
    lateinit var handle: TranscriptHandle
    compose.setContent {
      FastThemeProvider {
        val actions = remember { TranscriptActions({}, {}, {}, {}, {}, { _, _ -> }, EnvironmentId("env"), { Modifier }, { AuthorLine("", null) }) }
        handle = rememberTranscriptHandle()
        Transcript(rows, OlderHistory.None, emptySet(), actions, handle, Modifier.fillMaxWidth().height(420.dp))
      }
    }
    compose.waitForIdle()
    assertEquals(FollowMode.Following, handle.mode)

    compose.onRoot().performTouchInput { swipeDown(startY = 100f, endY = 380f) }
    compose.waitForIdle()
    assertEquals(FollowMode.Released, handle.mode)
    val anchor = handle.list.firstVisibleItemIndex

    rows = notices(100)
    compose.waitForIdle()
    assertEquals(FollowMode.Released, handle.mode)
    assertEquals(anchor, handle.list.firstVisibleItemIndex)
    assertTrue("far above bottom should show ScrollToEndButton", handle.showScrollToEnd)

    handle.scrollToEnd()
    compose.waitForIdle()
    assertEquals(FollowMode.Following, handle.mode)
    assertEquals(0, handle.distanceFromBottomPx)
    assertFalse(handle.showScrollToEnd)
  }

  @Test
  fun scrollToEndButtonRespects320dpHysteresisThresholdAndRepinsWithin24dp() {
    var rows by mutableStateOf<List<FeedRow>>(notices(80))
    lateinit var handle: TranscriptHandle
    compose.setContent {
      FastThemeProvider {
        val actions = remember { TranscriptActions({}, {}, {}, {}, {}, { _, _ -> }, EnvironmentId("env"), { Modifier }, { AuthorLine("", null) }) }
        handle = rememberTranscriptHandle()
        Transcript(rows, OlderHistory.None, emptySet(), actions, handle, Modifier.fillMaxWidth().height(420.dp))
      }
    }
    compose.waitForIdle()
    assertEquals(FollowMode.Following, handle.mode)

    compose.runOnIdle {
      handle.releaseFollow()
      handle.list.dispatchRawDelta(-120f)
    }
    compose.waitForIdle()
    assertEquals(FollowMode.Released, handle.mode)
    assertTrue(handle.distanceFromBottomPx in 50..handle.scrollToEndThresholdPx)
    assertFalse("small upward scroll under 320dp must not show ScrollToEndButton", handle.showScrollToEnd)

    compose.runOnIdle {
      runBlocking { handle.list.scrollToItem(10) }
    }
    compose.waitForIdle()
    assertTrue("scroll past 320dp must show ScrollToEndButton", handle.showScrollToEnd)

    compose.runOnIdle {
      runBlocking { handle.list.scrollToItem(handle.lastIndex, 1_000_000) }
    }
    compose.waitForIdle()
    assertEquals("resting within 24dp of bottom must re-pin to Following", FollowMode.Following, handle.mode)
    assertFalse(handle.showScrollToEnd)
  }

  @Test
  fun liveRunVisiblePreventsDuplicateWorkingBetweenHeaderAndTranscript() {
    val fold = RunFoldRow("run-fold:r1", null, RunId("r1"), FoldKind.Working, System.currentTimeMillis() - 5_000L, null, 0, 0, true)
    val rows = notices(60) + fold + NoticeRow("notice:tail", null, ItemId("tail"), NoticeLevel.Info, "Live output")
    lateinit var handle: TranscriptHandle
    compose.setContent {
      FastThemeProvider {
        ProvideTicker(1_000L) {
          val actions = remember { TranscriptActions({}, {}, {}, {}, {}, { _, _ -> }, EnvironmentId("env"), { Modifier }, { AuthorLine("", null) }) }
          handle = rememberTranscriptHandle()
          Transcript(rows, OlderHistory.None, emptySet(), actions, handle, Modifier.fillMaxWidth().height(420.dp))
        }
      }
    }
    compose.waitForIdle()
    assertTrue("at bottom live run fold is visible so header must suppress duplicate Working", handle.liveRunVisible)
    assertTrue(compose.onAllNodes(hasText("Working for", substring = true)).fetchSemanticsNodes().isNotEmpty())

    compose.runOnIdle {
      handle.releaseFollow()
      runBlocking { handle.list.scrollToItem(0) }
    }
    compose.waitForIdle()
    assertFalse("scrolled far up away from live run fold must expose header Working timer", handle.liveRunVisible)
  }

  @Test
  fun emptyThinkingRowAndLiveRunFoldWithoutAgentsRenderNoDeadChevronsOrClicks() {
    var toggled = false
    val emptyThinking = ReasoningRow("activity:live", null, ItemId(""), TextChunks.Empty, "", streaming = true, FeedLabel.Thought(live = true, count = 1))
    val workingFold = RunFoldRow("run-fold:r1", null, RunId("r1"), FoldKind.Working, System.currentTimeMillis() - 12_000L, null, 0, 0, true)
    compose.setContent {
      FastThemeProvider {
        ProvideTicker(1_000L) {
          Column {
            RunFold(workingFold, expanded = true) { toggled = true }
            Reasoning(emptyThinking, expanded = false, onToggle = { toggled = true })
          }
        }
      }
    }
    compose.waitForIdle()
    assertTrue(compose.onAllNodes(hasText("Working for", substring = true)).fetchSemanticsNodes().isNotEmpty())
    assertTrue(compose.onAllNodes(hasText("Thinking")).fetchSemanticsNodes().isNotEmpty())
    assertTrue("neither live Working fold without agents nor empty Thinking row should be clickable", compose.onAllNodes(hasClickAction()).fetchSemanticsNodes().isEmpty())
    assertFalse(toggled)
  }

  @Test
  fun transcriptItemsUpdateReusesLayoutWhenOnlyStreamingTailTextGrows() {
    val base = notices(100) + UserMessageRow("u1", null, MessageId("u1"), "Hi", emptyList(), 0, Delivery.Sent)
    val first = TranscriptItems(base + streamingRow("a1", "Hello", blocksCount = 2), "assistant:a1")
    val second = TranscriptItems.update(first, base + streamingRow("a1", "Hello world", blocksCount = 2), "assistant:a1")
    assertEquals(first.count, second.count)
    assertEquals(first.keyOf(first.count - 1), second.keyOf(second.count - 1))
    val third = TranscriptItems.update(second, base + streamingRow("a1", "Hello world", blocksCount = 3), "assistant:a1")
    assertEquals(first.count + 1, third.count)
    assertEquals("block:2:assistant:a1", third.keyOf(third.count - 1))
  }
}
