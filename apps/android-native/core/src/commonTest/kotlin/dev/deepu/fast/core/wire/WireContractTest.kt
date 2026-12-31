package dev.deepu.fast.core.wire

import dev.deepu.fast.core.testing.Golden
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.jsonPrimitive

class WireContractTest {
  private val records: Map<String, KeyTable> =
    mapOf(
      "threadItem" to ThreadItemKeys,
      "historyPage" to HistoryPageKeys,
      "projection" to ProjectionKeys,
      "thread" to ThreadKeys,
      "modelSelection" to ModelSelectionKeys,
      "lineage" to LineageKeys,
      "run" to RunKeys,
      "workspacePreparation" to WorkspacePreparationKeys,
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
      "itemDeferredWork" to DeferredKeys,
      "itemModelSwitch" to ModelSwitchKeys,
      "itemSteps" to StepKeys,
      "itemQuestions" to QuestionKeys,
      "itemQuestionOptions" to QuestionOptionKeys,
      "itemOptions" to ApprovalOptionKeys,
      "itemPushHooks" to PushHooksKeys,
      "itemPushHookCommands" to PushHookCommandKeys,
      "itemLinkedSender" to LinkedSenderKeys,
      "itemContext" to MessageContextKeys,
      "itemGuest" to GuestKeys,
      "itemChanges" to ChangeKeys,
      "itemFailure" to FailureKeys,
      "itemPreview" to PreviewKeys,
      "itemSource" to SourceKeys,
      "event" to EventKeys,
      "visit" to VisitKeys,
      "shellItem" to ShellItemKeys,
      "shellSnapshot" to ShellSnapshotKeys,
      "olderSettled" to OlderSettledKeys,
      "settledCount" to SettledCountKeys,
      "shellThread" to ShellThreadKeys,
      "pendingRequest" to PendingRequestKeys,
      "visibleMessage" to VisibleMessageKeys,
      "backgroundTask" to BackgroundTaskKeys,
      "group" to GroupKeys,
      "project" to ProjectKeys,
    ) + ItemTypes.variants.associateBy { "item.${it.type}" }

  private val literals: Map<String, KeyTable> =
    mapOf(
      "threadItemKinds" to ThreadItemKinds,
      "itemTypes" to ItemTypes,
      "eventTypes" to EventTypes,
      "shellItemKinds" to ShellItemKinds,
      "runStatuses" to WireTokens.runStatus,
      "itemStatuses" to WireTokens.itemStatus,
      "requestStatuses" to WireTokens.requestStatus,
      "runtimeModes" to WireTokens.runtimeMode,
      "interactionModes" to WireTokens.interactionMode,
      "settledOverrides" to WireTokens.settledOverride,
      "attemptStatuses" to WireTokens.attemptStatus,
      "requestKinds" to WireTokens.requestKind,
      "planKinds" to WireTokens.planKind,
      "planStatuses" to WireTokens.planStatus,
      "attachmentTypes" to WireTokens.image,
      "providerThreadStatuses" to WireTokens.notLoaded,
      "stepStatuses" to ItemTokens.stepStatus,
      "inputIntents" to ItemTokens.inputIntent,
      "noticeLevels" to ItemTokens.level,
      "assistantPhases" to ItemTokens.phase,
      "deliveries" to ItemTokens.asyncDelivery,
      "responseModes" to ItemTokens.messageResponse,
      "relationships" to WireTokens.subagent,
      "workspaceStrategies" to WireTokens.preparesWorktree,
      "fileOperations" to ItemTokens.fileAction,
      "approvalScopes" to ItemTokens.projectScope,
      "fullAccessOverrides" to ItemTokens.fullAccessOverride,
      "messageRoles" to WireTokens.role,
      "capabilityTypes" to WireTokens.capability,
      "rowVisibilities" to visibilities,
      "deltaTargets" to deltaTargets,
      "shellLocations" to locations,
    )

  private fun names(value: JsonElement): Set<String> = (value as JsonArray).map { it.jsonPrimitive.content }.toSet()

  @Test
  fun everyUpstreamFieldAndLiteralIsReadOrDeliberatelySkipped() {
    val contract = Golden.json("contract/fields")
    val tables = records + literals
    val drift = ArrayList<String>()
    for ((shape, fields) in contract) {
      val table = tables[shape]
      if (table == null) {
        drift.add("$shape has no decoder table")
        continue
      }
      val upstream = names(fields)
      val known = (table.read + table.skipped).toSet()
      val unseen = (upstream - known).sorted()
      val newerFields = when (shape) {
        "threadItem", "shellSnapshot" -> setOf("eventLogId")
        "shellItem" -> setOf("deleted", "eventLogId")
        "shellThread" -> setOf("lastResultAt", "latestRunPermissionDenied", "movedFrom")
        "thread" -> setOf("movedFrom", "launchedFrom")
        "item.command_execution" -> setOf("savedOutputPath")
        "item.dynamic_tool" -> setOf("outputExpired")
        "item.run_interrupt_request" -> setOf("stoppedBy")
        "item.user_input_request" -> setOf("answeredBy")
        "itemQuestions" -> setOf("maxSelections")
        else -> emptySet()
      }
      val gone = (known - upstream - newerFields).sorted()
      if (unseen.isNotEmpty()) drift.add("$shape gained $unseen")
      if (gone.isNotEmpty()) drift.add("$shape no longer has $gone")
      val both = table.read.intersect(table.skipped.toSet())
      if (both.isNotEmpty()) drift.add("$shape both reads and skips $both")
    }
    for (shape in tables.keys - contract.keys) drift.add("$shape is not in the upstream contract")
    assertEquals("", drift.joinToString("\n"))
  }

  @Test
  fun everyReadFieldUpstreamRequiresIsRequiredHereUnlessDeliberatelyTolerated() {
    val contract = Golden.json("contract/required")
    val drift = ArrayList<String>()
    for ((shape, table) in records) {
      val upstream = names(contract[shape] ?: error("$shape is not in the upstream contract"))
      val expected = upstream.intersect(table.read.toSet()) - table.toleratedNames.toSet()
      val declared = table.requiredNames.toSet()
      val missing = (expected - declared).sorted()
      val extra = (declared - upstream).sorted()
      val looseTolerance = (table.toleratedNames.toSet() - upstream).sorted()
      if (missing.isNotEmpty()) drift.add("$shape reads required $missing leniently")
      if (extra.isNotEmpty()) drift.add("$shape requires optional $extra")
      if (looseTolerance.isNotEmpty()) drift.add("$shape tolerates optional $looseTolerance")
    }
    assertEquals("", drift.joinToString("\n"))
  }
}
