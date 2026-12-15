package dev.deepu.fast.app.fake

import dev.deepu.fast.core.EnvironmentId
import dev.deepu.fast.core.ItemId
import dev.deepu.fast.core.MessageId
import dev.deepu.fast.core.ProjectId
import dev.deepu.fast.core.RunId
import dev.deepu.fast.core.RuntimeRequestId
import dev.deepu.fast.core.ThreadId
import dev.deepu.fast.core.ThreadRef
import dev.deepu.fast.core.model.ApprovalCard
import dev.deepu.fast.core.model.ApprovalDecision
import dev.deepu.fast.core.model.ApprovalOption
import dev.deepu.fast.core.model.AssistantMessageRow
import dev.deepu.fast.core.model.Delivery
import dev.deepu.fast.core.model.DividerKind
import dev.deepu.fast.core.model.DividerRow
import dev.deepu.fast.core.model.ErrorRow
import dev.deepu.fast.core.model.FeedRow
import dev.deepu.fast.core.model.FoldKind
import dev.deepu.fast.core.model.NoticeLevel
import dev.deepu.fast.core.model.NoticeRow
import dev.deepu.fast.core.model.PendingCard
import dev.deepu.fast.core.model.PlanRow
import dev.deepu.fast.core.model.Question
import dev.deepu.fast.core.model.QuestionCard
import dev.deepu.fast.core.model.QuestionOption
import dev.deepu.fast.core.model.ReasoningRow
import dev.deepu.fast.core.model.RowStatus
import dev.deepu.fast.core.model.RunFoldRow
import dev.deepu.fast.core.model.SubagentRow
import dev.deepu.fast.core.model.SubagentStatus
import dev.deepu.fast.core.model.SyncState
import dev.deepu.fast.core.model.ThreadListRow
import dev.deepu.fast.core.model.ThreadListSection
import dev.deepu.fast.core.model.ThreadListState
import dev.deepu.fast.core.model.UnsupportedRow
import dev.deepu.fast.core.model.UserMessageRow
import dev.deepu.fast.core.model.WorkEntry
import dev.deepu.fast.core.model.WorkGroupRow
import dev.deepu.fast.core.model.WorkKind
import kotlin.random.Random

object FakeData {
  val environment = EnvironmentId("env-fake")
  val secondEnvironment = EnvironmentId("env-fake-2")
  const val BIG_THREAD = "t-big"
  const val FAILED_SEND_THREAD = "t-failed"
  const val APPROVAL_THREAD = "t-approval"
  const val QUESTION_THREAD = "t-question"
  const val BIG_ROW_COUNT = 3_000

  private val projects =
    listOf(
      ProjectId("p-web") to "acme-web",
      ProjectId("p-api") to "billing-api",
      ProjectId("p-app") to "field-app",
      ProjectId("p-docs") to "handbook",
    )

  private val titles =
    listOf(
      "Fix flaky checkout test on CI",
      "Add dark mode to settings",
      "Migrate auth to short-lived tokens",
      "Profile cold start on low-end phones",
      "Write onboarding guide for new hires",
      "Paginate the invoices endpoint",
      "Replace moment with date-fns",
      "Investigate memory spike in the image cache",
      "Rename billing plans in the dashboard",
      "Speed up the search index rebuild",
      "Clean up unused feature flags",
      "Draft the Q3 roadmap summary",
      "Add retries to the webhook sender",
      "Port the export job to the new queue",
      "Explain the sync conflict resolution rules",
      "Tidy the README badges",
    )

  private val providers = listOf("Codex" to "codex", "Claude" to "claude", "Cursor" to "cursor")

  fun threadList(now: Long): ThreadListState {
    val rows = ArrayList<ThreadListRow>()
    fun row(
      id: String,
      section: ThreadListSection,
      title: String,
      status: RowStatus,
      updatedAgoMs: Long,
      index: Int,
      pinned: Boolean = false,
      unread: Boolean = false,
      errorText: String? = null,
      statusSinceAgoMs: Long? = null,
      snoozedForMs: Long? = null,
    ) {
      val (projectId, projectTitle) = projects[index % projects.size]
      val (providerLabel, providerId) = providers[index % providers.size]
      rows +=
        ThreadListRow(
          ref = ThreadRef(environment, ThreadId(id)),
          section = section,
          sortKey = rows.size.toString().padStart(4, '0'),
          title = title,
          projectId = projectId,
          projectTitle = projectTitle,
          environmentLabel = null,
          providerInstanceId = providerId,
          providerLabel = providerLabel,
          status = status,
          statusSinceEpochMs = statusSinceAgoMs?.let { now - it },
          updatedAtEpochMs = now - updatedAgoMs,
          settledAtEpochMs = if (section == ThreadListSection.Settled) now - updatedAgoMs else null,
          snoozedUntilEpochMs = snoozedForMs?.let { now + it },
          pinned = pinned,
          unread = unread,
          errorText = errorText,
          groupName = null,
          previewText = null,
        )
    }
    val minute = 60_000L
    val hour = 60 * minute
    row("t-pin-1", ThreadListSection.Pinned, "Release checklist for 2.4", RowStatus.Idle, 3 * hour, 0, pinned = true)
    row("t-pin-2", ThreadListSection.Pinned, "Weekly dependency bumps", RowStatus.Done, 20 * minute, 1, pinned = true, unread = true)
    row(BIG_THREAD, ThreadListSection.Active, "Refactor the sync engine (3,000 rows)", RowStatus.Idle, 2 * minute, 2)
    row(APPROVAL_THREAD, ThreadListSection.Active, "Deploy the preview environment", RowStatus.Approval, 1 * minute, 3)
    row(QUESTION_THREAD, ThreadListSection.Active, "Pick a database for the analytics service", RowStatus.Input, 4 * minute, 0)
    row("t-failed", ThreadListSection.Active, "Upgrade the build toolchain", RowStatus.Failed, 40 * minute, 1, errorText = "Process exited with code 137 (out of memory)")
    row("t-limited", ThreadListSection.Active, "Summarize last week's incidents", RowStatus.Limited, 2 * hour, 2, errorText = "Usage limit reached. Resets at 4:00 PM")
    titles.take(8).forEachIndexed { i, title ->
      row("t-active-$i", ThreadListSection.Active, title, if (i % 3 == 0) RowStatus.Done else RowStatus.Idle, (i + 1) * 47 * minute, i, unread = i % 3 == 0)
    }
    row("t-work-1", ThreadListSection.Working, "Run the full end-to-end suite", RowStatus.Working, 1 * minute, 1, statusSinceAgoMs = 83_000)
    row("t-work-2", ThreadListSection.Working, "Generate API client from the OpenAPI spec", RowStatus.Preparing, 1 * minute, 2, statusSinceAgoMs = 9_000)
    row("t-work-3", ThreadListSection.Working, "Backfill the search index", RowStatus.Waiting, 5 * minute, 3, statusSinceAgoMs = 312_000)
    titles.drop(8).take(4).forEachIndexed { i, title ->
      row("t-snooze-$i", ThreadListSection.Snoozed, title, RowStatus.Idle, (i + 2) * hour, i, snoozedForMs = (i + 1) * 3 * hour)
    }
    for (i in 0 until 40) {
      val title = titles[(i + 5) % titles.size] + if (i >= titles.size) " (follow-up ${i / titles.size})" else ""
      row("t-settled-$i", ThreadListSection.Settled, title, RowStatus.Idle, (i + 1) * 5 * hour, i)
    }
    val counts = rows.groupingBy { it.section }.eachCount()
    return ThreadListState(rows, counts, SyncState.Live)
  }

  fun pendingFor(threadId: String): List<PendingCard> =
    when (threadId) {
      APPROVAL_THREAD ->
        listOf(
          ApprovalCard(
            requestId = RuntimeRequestId("req-approval-1"),
            kind = "command",
            title = "Run a command",
            detail = "pnpm install --frozen-lockfile && pnpm run build:preview -- --target staging",
            reason = "Needs network access to download packages.",
            options =
              listOf(
                ApprovalOption(ApprovalDecision.Accept, "Allow once"),
                ApprovalOption(ApprovalDecision.AcceptForSession, "Allow session", "Also allows every later command in this session."),
                ApprovalOption(ApprovalDecision.Decline, "Decline"),
              ),
            supportsFeedback = true,
            inFlight = false,
          )
        )
      QUESTION_THREAD ->
        listOf(
          QuestionCard(
            requestId = RuntimeRequestId("req-question-1"),
            questions =
              listOf(
                Question(
                  id = "db",
                  header = "Storage",
                  prompt = "Which database should the analytics service use?",
                  options =
                    listOf(
                      QuestionOption("Postgres", "Reuse the main cluster with a new schema.", "postgres"),
                      QuestionOption("ClickHouse", "Columnar store, better for large scans.", "clickhouse"),
                      QuestionOption("SQLite", "Simplest. Fine for one node.", "sqlite"),
                    ),
                  multiSelect = false,
                  minSelections = 1,
                  required = true,
                  allowCustomAnswer = true,
                ),
                Question(
                  id = "extras",
                  header = null,
                  prompt = "Which extras should I set up?",
                  options =
                    listOf(
                      QuestionOption("Backups", null, "backups"),
                      QuestionOption("Dashboards", null, "dashboards"),
                      QuestionOption("Alerts", null, "alerts"),
                    ),
                  multiSelect = true,
                  minSelections = 0,
                  required = false,
                  allowCustomAnswer = false,
                ),
              ),
            dismissible = true,
            inFlight = false,
          )
        )
      else -> emptyList()
    }

  private val paragraphs =
    listOf(
      "I looked at how the reducer applies patches and found that **every delta re-sorts the whole message list**. That is quadratic once a thread passes a few thousand rows.",
      "The fix keeps a sorted index keyed by `sequence` and inserts in place. Reads stay `O(log n)` and the hot path no longer allocates a new list per event.",
      "See [the design note](https://example.com/notes/sync) for the reasoning behind the cursor format, and _why_ we write it in the same transaction as the rows.",
      "Tests pass locally. The one flaky case was a timing assumption in `awaitIdle`, which I replaced with an explicit completion marker.",
      "Next I would like to measure the cold path on a mid-range phone before changing the batch size again.",
    )

  private val codeSamples =
    listOf(
      "kotlin" to
        """fun applyPatch(state: ThreadState, patch: Patch): ThreadState {
    val index = state.index.binarySearch(patch.sequence)
    // insert without re-sorting the whole list
    val rows = state.rows.toMutableList().apply { add(-(index + 1), patch.row) }
    return state.copy(rows = rows, cursor = patch.sequence + 1)
}""",
      "ts" to
        """export async function flush(batch: Row[], cursor: number): Promise<void> {
  const started = performance.now();
  await db.transaction(async (tx) => {
    for (const row of batch) await tx.put("rows", row);
    await tx.put("cursor", { value: cursor });
  });
  log("flushed", batch.length, performance.now() - started);
}""",
      "bash" to "pnpm run test --filter sync -- --runInBand\ngit diff --stat origin/main...HEAD",
    )

  private val commands =
    listOf(
      "rg -n \"applyPatch\" packages/sync",
      "pnpm run test --filter sync",
      "git status --short",
      "sed -n 1,120p packages/sync/src/reducer.ts",
      "node scripts/bench.mjs --rows 3000",
    )

  private val files =
    listOf("packages/sync/src/reducer.ts", "packages/sync/src/cursor.ts", "apps/web/src/feed.tsx", "docs/sync.md")

  fun transcript(threadId: String, rowCount: Int, now: Long): List<FeedRow> {
    val random = Random(threadId.hashCode())
    val rows = ArrayList<FeedRow>(rowCount + 16)
    var turn = 0
    var at = now - rowCount * 45_000L
    while (rows.size < rowCount) {
      turn++
      at += 30_000
      val runId = RunId("run-$turn")
      rows +=
        UserMessageRow(
          key = "user-$turn",
          foldKey = null,
          revision = 1,
          messageId = MessageId("m-user-$turn"),
          text =
            if (turn % 4 == 0) "Can you also check the cursor write path? I think it races with the flush on reconnect, especially after the app comes back from background."
            else "Turn $turn: ${titles[turn % titles.size].lowercase()}.",
          attachments = emptyList(),
          sentAtEpochMs = at,
          delivery = Delivery.Sent,
        )
      if (turn % 25 == 0) {
        rows += DividerRow("divider-$turn", null, 1, DividerKind.Compaction, "Context compaction", active = false, failed = false)
      }
      val foldKey = "fold-$turn"
      val hiddenStart = rows.size + 1
      val foldIndex = rows.size
      rows += RunFoldRow(foldKey, null, 1, runId, FoldKind.Worked, at, at + 60_000 + random.nextLong(240_000), 0, 0)
      val groups = 1 + random.nextInt(3)
      for (g in 0 until groups) {
        if (random.nextInt(3) == 0) {
          val summary = if (g == 0) "Checking the flush order" else ""
          rows += ReasoningRow("reasoning-$turn-$g", foldKey, 1, ItemId("r-$turn-$g"), paragraphs[random.nextInt(paragraphs.size)], streaming = false, summary = summary)
        }
        val entries =
          List(1 + random.nextInt(5)) { e ->
            val kind = WorkKind.entries[random.nextInt(4)]
            WorkEntry(
              itemId = ItemId("w-$turn-$g-$e"),
              kind = kind,
              label =
                when (kind) {
                  WorkKind.Command -> "Ran ${commands[random.nextInt(commands.size)]}"
                  WorkKind.Edit -> "Edited ${files[random.nextInt(files.size)]}"
                  WorkKind.Read -> "Read ${files[random.nextInt(files.size)]}"
                  else -> "Searched for \"applyPatch\""
                },
              detail = if (kind == WorkKind.Command) "exit 0\n12 files changed, 340 insertions(+), 118 deletions(-)" else null,
              live = false,
              failed = false,
              exitCode = if (kind == WorkKind.Command) 0 else null,
            )
          }
        rows +=
          WorkGroupRow(
            key = "work-$turn-$g",
            foldKey = foldKey,
            revision = 1,
            summary = if (entries.size == 1) entries[0].label else "Ran ${entries.size} tools",
            live = false,
            failed = false,
            entries = entries,
          )
        if (random.nextInt(4) == 0) {
          rows +=
            AssistantMessageRow(
              "interim-$turn-$g",
              foldKey,
              1,
              MessageId("m-interim-$turn-$g"),
              FakeMarkdown.parse(paragraphs[random.nextInt(paragraphs.size)]),
              streaming = false,
            )
        }
      }
      if (turn % 17 == 0) {
        rows += SubagentRow("sub-$turn", foldKey, 1, ItemId("s-$turn"), "Review the reducer changes", "claude", SubagentStatus.Done, at, at + 90_000)
      }
      if (turn % 31 == 0) {
        rows += ErrorRow("error-$turn", foldKey, 1, ItemId("e-$turn"), "tool", "Command timed out after 120s: pnpm run e2e", at + 20_000)
      }
      val hidden = rows.size - hiddenStart
      rows[foldIndex] = (rows[foldIndex] as RunFoldRow).copy(hiddenRowCount = hidden, agentCount = if (turn % 17 == 0) 1 else 0)
      rows +=
        AssistantMessageRow(
          "assistant-$turn",
          null,
          1,
          MessageId("m-assistant-$turn"),
          FakeMarkdown.parse(finalReply(turn, random)),
          streaming = false,
        )
      if (turn % 40 == 0) {
        rows += PlanRow("plan-$turn", null, 1, ItemId("plan-$turn"), FakeMarkdown.parse(planText), streaming = false)
      }
      if (turn % 53 == 0) {
        rows += NoticeRow("notice-$turn", null, 1, ItemId("n-$turn"), NoticeLevel.Warning, "The provider restarted. Context from before this point was summarized.")
      }
      if (turn % 61 == 0) {
        rows += UnsupportedRow("unsupported-$turn", null, 1, ItemId("u-$turn"), "mcpApp", "Interactive chart (MCP app)")
      }
      at += 60_000
    }
    if (threadId == FAILED_SEND_THREAD) {
      rows +=
        UserMessageRow("user-failed", null, 1, MessageId("m-user-failed"), "Retry the build with 8 GB of heap.", emptyList(), at, Delivery.Failed)
    }
    return rows
  }

  private const val planText =
    "## Plan\n1. Add a sorted index to the reducer\n2. Batch writes every 500 ms\n3. Write the cursor in the same transaction\n4. Measure on a mid-range phone"

  private fun finalReply(turn: Int, random: Random): String {
    val sb = StringBuilder()
    sb.append(paragraphs[turn % paragraphs.size]).append("\n\n")
    when (turn % 6) {
      0 -> {
        val (lang, code) = codeSamples[random.nextInt(codeSamples.size)]
        sb.append("```").append(lang).append('\n').append(code).append("\n```\n\n")
      }
      1 -> sb.append("- Kept the public API unchanged\n- Removed the second sort\n- [x] Added a regression test\n- [ ] Measure on device\n\n")
      2 -> sb.append("| Rows | Before | After |\n| --- | --- | --- |\n| 500 | 4 ms | 1 ms |\n| 3,000 | 61 ms | 3 ms |\n| 10,000 | 690 ms | 9 ms |\n\n")
      3 -> sb.append("### Summary\n\n> The cursor is only advanced after the rows it covers are durable.\n\n")
      else -> {}
    }
    sb.append(paragraphs[(turn + 2) % paragraphs.size])
    return sb.toString()
  }

  fun streamingReply(): String {
    val sb = StringBuilder()
    var i = 0
    while (sb.length < 20_000) {
      sb.append("### Step ${i + 1}\n\n")
      sb.append(paragraphs[i % paragraphs.size]).append(' ').append(paragraphs[(i + 1) % paragraphs.size]).append("\n\n")
      if (i % 3 == 1) {
        val (lang, code) = codeSamples[i % codeSamples.size]
        sb.append("```").append(lang).append('\n').append(code).append("\n```\n\n")
      }
      if (i % 4 == 2) sb.append("- First point about step ${i + 1}\n- Second point with `inline code`\n- Third point\n\n")
      i++
    }
    return sb.toString()
  }

  fun shortTranscript(threadId: String, now: Long): List<FeedRow> = transcript(threadId, 14, now)
}
