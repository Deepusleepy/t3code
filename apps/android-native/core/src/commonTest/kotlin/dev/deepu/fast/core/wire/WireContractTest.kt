package dev.deepu.fast.core.wire

import dev.deepu.fast.core.testing.Golden
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.jsonPrimitive

class WireContractTest {
  private val tables: Map<String, KeyTable> =
    mapOf(
      "threadItem" to ThreadItemKeys,
      "threadItemKinds" to ThreadItemKinds,
      "historyPage" to HistoryPageKeys,
      "projection" to ProjectionKeys,
      "thread" to ThreadKeys,
      "modelSelection" to ModelSelectionKeys,
      "lineage" to LineageKeys,
      "run" to RunKeys,
      "attempt" to AttemptKeys,
      "message" to MessageKeys,
      "attachment" to AttachmentKeys,
      "request" to RequestKeys,
      "capability" to CapabilityKeys,
      "subagent" to SubagentKeys,
      "plan" to PlanKeys,
      "checkpoint" to CheckpointKeys,
      "checkpointFile" to CheckpointFileKeys,
      "fileTotals" to FileTotalsKeys,
      "providerThread" to ProviderThreadKeys,
      "row" to RowKeys,
      "item" to ItemKeys,
      "itemTypes" to ItemTypes,
      "itemDeferredWork" to DeferredKeys,
      "itemModelSwitch" to ModelSwitchKeys,
      "itemSteps" to StepKeys,
      "itemQuestions" to QuestionKeys,
      "itemQuestionOptions" to QuestionOptionKeys,
      "itemOptions" to ApprovalOptionKeys,
      "itemChanges" to ChangeKeys,
      "itemFailure" to FailureKeys,
      "itemPreview" to PreviewKeys,
      "itemSource" to SourceKeys,
      "event" to EventKeys,
      "eventTypes" to EventTypes,
      "visit" to VisitKeys,
      "shellItem" to ShellItemKeys,
      "shellItemKinds" to ShellItemKinds,
      "shellSnapshot" to ShellSnapshotKeys,
      "olderSettled" to OlderSettledKeys,
      "settledCount" to SettledCountKeys,
      "shellThread" to ShellThreadKeys,
      "pendingRequest" to PendingRequestKeys,
      "visibleMessage" to VisibleMessageKeys,
      "backgroundTask" to BackgroundTaskKeys,
      "group" to GroupKeys,
      "project" to ProjectKeys,
      "runStatuses" to WireTokens.runStatus,
      "itemStatuses" to itemStatus,
      "requestStatuses" to WireTokens.requestStatus,
      "messageRoles" to WireTokens.role,
      "capabilityTypes" to WireTokens.capability,
      "rowVisibilities" to visibilities,
      "deltaTargets" to deltaTargets,
      "shellLocations" to locations,
    )

  @Test
  fun everyUpstreamFieldAndLiteralIsReadOrDeliberatelySkipped() {
    val contract = Golden.json("contract/fields")
    val drift = ArrayList<String>()
    for ((shape, fields) in contract) {
      val table = tables[shape]
      if (table == null) {
        drift.add("$shape has no decoder table")
        continue
      }
      val upstream = (fields as JsonArray).map { it.jsonPrimitive.content }.toSet()
      val known = (table.read + table.skipped).toSet()
      val unseen = (upstream - known).sorted()
      val gone = (known - upstream).sorted()
      if (unseen.isNotEmpty()) drift.add("$shape gained $unseen")
      if (gone.isNotEmpty()) drift.add("$shape no longer has $gone")
      val both = table.read.intersect(table.skipped.toSet())
      if (both.isNotEmpty()) drift.add("$shape both reads and skips $both")
    }
    for (shape in tables.keys - contract.keys) drift.add("$shape is not in the upstream contract")
    assertEquals("", drift.joinToString("\n"))
  }
}
