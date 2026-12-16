package dev.deepu.fast.app.ui

import dev.deepu.fast.core.present.CallState
import dev.deepu.fast.core.present.CompactionState
import dev.deepu.fast.core.present.FeedLabel
import dev.deepu.fast.core.present.Steps
import dev.deepu.fast.core.present.WorkAction
import kotlin.test.assertEquals
import org.junit.Test

class WordsTest {
  @Test
  fun everyFeedLabelReadsAsTheAppsEnglish() {
    val wrong = GOLDEN.filter { (label, english) -> Words.say(label) != english }.map { (label, english) -> "$label: expected \"$english\", got \"${Words.say(label)}\"" }
    assertEquals(emptyList(), wrong)
  }

  @Test
  fun theGoldenTableCoversEveryKindOfLabelAndEveryStockPhrase() {
    val kinds = FeedLabel::class.java.declaredClasses.filter { FeedLabel::class.java.isAssignableFrom(it) }.toSet()
    assertEquals(kinds, GOLDEN.map { (label, _) -> kindOf(label) }.toSet())
    assertEquals(FeedLabel.Stock.entries.toSet(), GOLDEN.mapNotNull { (label, _) -> label as? FeedLabel.Stock }.toSet())
    assertEquals(WorkAction.entries.toSet(), GOLDEN.flatMap { (label, _) -> (label as? FeedLabel.Tally)?.let { listOfNotNull(it.first, it.second) }.orEmpty() }.map { it.action }.toSet())
    assertEquals(CallState.entries.toSet(), GOLDEN.mapNotNull { (label, _) -> (label as? FeedLabel.Command)?.state }.toSet())
    assertEquals(CompactionState.entries.toSet(), GOLDEN.mapNotNull { (label, _) -> (label as? FeedLabel.Compaction)?.state }.toSet())
  }

  private fun kindOf(label: FeedLabel): Class<*> =
    when (label) {
      is FeedLabel.Said -> FeedLabel.Said::class.java
      is FeedLabel.Thought -> FeedLabel.Thought::class.java
      is FeedLabel.WaitingOn -> FeedLabel.WaitingOn::class.java
      is FeedLabel.Tally -> FeedLabel.Tally::class.java
      is FeedLabel.Command -> FeedLabel.Command::class.java
      is FeedLabel.Read -> FeedLabel.Read::class.java
      is FeedLabel.Search -> FeedLabel.Search::class.java
      is FeedLabel.Files -> FeedLabel.Files::class.java
      is FeedLabel.Changed -> FeedLabel.Changed::class.java
      is FeedLabel.SwitchedTo -> FeedLabel.SwitchedTo::class.java
      is FeedLabel.Compaction -> FeedLabel.Compaction::class.java
      is FeedLabel.Unknown -> FeedLabel.Unknown::class.java
      is FeedLabel.Stock -> FeedLabel.Stock::class.java
    }

  private companion object {
    fun steps(action: WorkAction, count: Int) = Steps(action, count)

    val GOLDEN: List<Pair<FeedLabel, String>> =
      listOf(
        FeedLabel.Said("Check the layout.") to "Check the layout.",
        FeedLabel.Thought(live = true, count = 3) to "Thinking",
        FeedLabel.Thought(live = false, count = 1) to "Thought",
        FeedLabel.Thought(live = false, count = 4) to "Thought (×4)",
        FeedLabel.WaitingOn(1) to "Waiting on 1 agent",
        FeedLabel.WaitingOn(3) to "Waiting on 3 agents",
        FeedLabel.Tally(steps(WorkAction.Read, 1), null, 0) to "Read 1 file",
        FeedLabel.Tally(steps(WorkAction.Read, 2), steps(WorkAction.Edit, 1), 0) to "Read 2 files and changed 1 file",
        FeedLabel.Tally(steps(WorkAction.Edit, 3), steps(WorkAction.Command, 1), 1) to "Changed 3 files, ran 1 command, and performed 1 other action",
        FeedLabel.Tally(steps(WorkAction.Command, 2), steps(WorkAction.ThreadCreate, 1), 4) to "Ran 2 commands, created 1 thread, and performed 4 other actions",
        FeedLabel.Tally(steps(WorkAction.ThreadCreate, 2), steps(WorkAction.WebSearch, 1), 0) to "Created 2 threads and searched the web 1 time",
        FeedLabel.Tally(steps(WorkAction.WebSearch, 3), steps(WorkAction.FileSearch, 1), 0) to "Searched the web 3 times and searched files",
        FeedLabel.Tally(steps(WorkAction.FileSearch, 5), steps(WorkAction.CodeSearch, 1), 0) to "Searched files and searched code 1 time",
        FeedLabel.Tally(steps(WorkAction.CodeSearch, 2), steps(WorkAction.Tool, 1), 0) to "Searched code 2 times and used 1 tool",
        FeedLabel.Tally(steps(WorkAction.Tool, 2), steps(WorkAction.Update, 1), 0) to "Used 2 tools and received 1 update",
        FeedLabel.Tally(steps(WorkAction.Update, 6), null, 0) to "Received 6 updates",
        FeedLabel.Command("gradle", CallState.Running) to "Running gradle",
        FeedLabel.Command("ls", CallState.Ran) to "Ran ls",
        FeedLabel.Command("git", CallState.Failed) to "Failed git",
        FeedLabel.Command("rm", CallState.Declined) to "Declined rm",
        FeedLabel.Command(null, CallState.Stopped) to "Stopped command",
        FeedLabel.Read("src/App.kt", 0) to "Read src/App.kt",
        FeedLabel.Read("src/App.kt", 2) to "Read src/App.kt +2 more",
        FeedLabel.Read(null, 0) to "Read file",
        FeedLabel.Search("TODO", null, "src") to "Searched TODO in src",
        FeedLabel.Search(null, "*.kt", "app") to "Searched files *.kt in app",
        FeedLabel.Search(null, "*.kt", null) to "Searched files *.kt",
        FeedLabel.Search("TODO", null, null) to "Searched TODO",
        FeedLabel.Search(null, null, "docs") to "Searched in docs",
        FeedLabel.Files("README.md", 0) to "README.md",
        FeedLabel.Files("README.md", 1) to "README.md +1 more",
        FeedLabel.Changed("App.kt", 1) to "Changed App.kt",
        FeedLabel.Changed("App.kt", 4) to "Changed 4 files",
        FeedLabel.SwitchedTo("gpt-5") to "Switched to gpt-5",
        FeedLabel.Compaction(CompactionState.Running, null, null) to "Compacting context",
        FeedLabel.Compaction(CompactionState.Failed, null, null) to "Context compaction failed",
        FeedLabel.Compaction(CompactionState.Stopped, null, null) to "Context compaction stopped",
        FeedLabel.Compaction(CompactionState.Done, null, 900) to "Context compacted",
        FeedLabel.Compaction(CompactionState.Done, 950, 12) to "Context compacted 950 → 12 tokens",
        FeedLabel.Compaction(CompactionState.Done, 1_000, 1_550) to "Context compacted 1K → 1.6K tokens",
        FeedLabel.Compaction(CompactionState.Done, 123_456, 12_345) to "Context compacted 123.5K → 12.3K tokens",
        FeedLabel.Compaction(CompactionState.Done, 999_950, 999_949) to "Context compacted 1M → 999.9K tokens",
        FeedLabel.Compaction(CompactionState.Done, 2_000_000, 1_250_000) to "Context compacted 2M → 1.3M tokens",
        FeedLabel.Unknown("context_window_update") to "Context window update",
        FeedLabel.Stock.NewSession to "New session",
        FeedLabel.Stock.Command to "Command",
        FeedLabel.Stock.WebSearch to "Searched the web",
        FeedLabel.Stock.FileSearch to "Searched files",
        FeedLabel.Stock.ToolCall to "Tool call",
        FeedLabel.Stock.ApprovalRequested to "Approval requested",
        FeedLabel.Stock.InputRequested to "Input requested",
        FeedLabel.Stock.InterruptRequested to "Interrupt requested",
        FeedLabel.Stock.RunInterrupted to "Run interrupted",
        FeedLabel.Stock.UsageLimit to "Usage limit reached",
        FeedLabel.Stock.ProviderError to "Provider error",
        FeedLabel.Stock.Handoff to "Context handed off",
        FeedLabel.Stock.Fork to "Thread forked",
        FeedLabel.Stock.ThreadCreated to "Thread created",
        FeedLabel.Stock.FeedbackRequest to "Feedback request",
        FeedLabel.Stock.MoveThread to "Move this thread",
        FeedLabel.Stock.LinkAccount to "Link account",
        FeedLabel.Stock.ProposedPlan to "Proposed plan",
        FeedLabel.Stock.UserMessage to "User message",
        FeedLabel.Stock.AssistantMessage to "Assistant message",
        FeedLabel.Stock.Subagent to "Subagent",
      )
  }
}
