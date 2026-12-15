package dev.deepu.fast.core.feed

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject

class TurnItemDecoderTest {
  private val variants: List<JsonObject> =
    Json.parseToJsonElement(FeedFixtures.resource("turn-item-variants.json")).jsonArray.map { it.jsonObject }

  @Test
  fun everyProtocolVariantDecodesToItsOwnType() {
    val expected =
      mapOf(
        "notification" to TurnItem.Notification::class,
        "user_message" to TurnItem.UserMessage::class,
        "assistant_message" to TurnItem.AssistantMessage::class,
        "reasoning" to TurnItem.Reasoning::class,
        "proposed_plan" to TurnItem.ProposedPlan::class,
        "todo_list" to TurnItem.TodoList::class,
        "user_input_request" to TurnItem.UserInputRequest::class,
        "file_change" to TurnItem.FileChange::class,
        "command_execution" to TurnItem.CommandExecution::class,
        "file_search" to TurnItem.FileSearch::class,
        "web_search" to TurnItem.WebSearch::class,
        "approval_request" to TurnItem.ApprovalRequest::class,
        "checkpoint" to TurnItem.Checkpoint::class,
        "run_interrupt_request" to TurnItem.RunInterruptRequest::class,
        "run_interrupt_result" to TurnItem.RunInterruptResult::class,
        "system_notice" to TurnItem.SystemNotice::class,
        "error" to TurnItem.Error::class,
        "compaction" to TurnItem.Compaction::class,
        "handoff" to TurnItem.Handoff::class,
        "fork" to TurnItem.Fork::class,
        "thread_created" to TurnItem.ThreadCreated::class,
        "secret_request" to TurnItem.SecretRequest::class,
        "link_request" to TurnItem.LinkRequest::class,
        "feedback_request" to TurnItem.FeedbackRequest::class,
        "handoff_request" to TurnItem.HandoffRequest::class,
        "subagent" to TurnItem.Subagent::class,
        "dynamic_tool" to TurnItem.DynamicTool::class,
      )
    assertEquals(27, variants.size)
    assertEquals(expected.keys, variants.map { (it["type"] as JsonPrimitive).content }.toSet())
    for (json in variants) {
      val decoded = TurnItemDecoder.decode(json)
      val type = (json["type"] as JsonPrimitive).content
      assertEquals(expected.getValue(type), decoded::class, "decoding $type")
      assertEquals(type, decoded.header.type)
      assertEquals("r1", decoded.header.runId?.value)
      assertEquals(FeedFixtures.BASE_MS, decoded.header.createdAtMs)
    }
  }

  @Test
  fun unknownFieldsAndTypesAreTolerated() {
    val withExtras =
      JsonObject(variants.first { (it["type"] as JsonPrimitive).content == "command_execution" } + ("futureField" to JsonPrimitive(42)))
    val command = assertIs<TurnItem.CommandExecution>(TurnItemDecoder.decode(withExtras))
    assertTrue(command.input.isNotEmpty())

    val unknown = JsonObject(variants.first() + ("type" to JsonPrimitive("hologram")))
    val decoded = assertIs<TurnItem.Unknown>(TurnItemDecoder.decode(unknown))
    assertEquals("hologram", decoded.header.type)
  }

  @Test
  fun missingOptionalFieldsFallBackInsteadOfThrowing() {
    val bare = JsonObject(mapOf("id" to JsonPrimitive("x"), "type" to JsonPrimitive("assistant_message")))
    val assistant = assertIs<TurnItem.AssistantMessage>(TurnItemDecoder.decode(bare))
    assertEquals("", assistant.text)
    assertEquals("x", assistant.messageId)
  }

  @Test
  fun longBoundaryDoesNotWrapOverflow() {
    val maxJson = Json.parseToJsonElement("""{"id":"x","type":"compaction","beforeTokenCount":9223372036854775807}""").jsonObject
    val overflowJson = Json.parseToJsonElement("""{"id":"x","type":"compaction","beforeTokenCount":9223372036854775808}""").jsonObject
    val maxItem = assertIs<TurnItem.Compaction>(TurnItemDecoder.decode(maxJson))
    val overflowItem = assertIs<TurnItem.Compaction>(TurnItemDecoder.decode(overflowJson))
    assertEquals(Long.MAX_VALUE, maxItem.beforeTokens)
    assertEquals(Long.MAX_VALUE, overflowItem.beforeTokens)
  }

  @Test
  fun truncateDoesNotSplitSurrogatePair() {
    val input = "a".repeat(198) + "\uD83D\uDE00more"
    val truncated = FeedLabels.truncate(input, FeedLabels.LABEL_MAX_LENGTH)
    assertEquals("a".repeat(198) + "…", truncated)
    assertTrue(truncated.none { it.isHighSurrogate() || it.isLowSurrogate() })
  }
}
