package dev.deepu.fast.core.feed

import dev.deepu.fast.core.ItemId
import dev.deepu.fast.core.MessageId
import dev.deepu.fast.core.model.AttachmentChip
import dev.deepu.fast.core.model.Delivery
import dev.deepu.fast.core.model.FeedRow
import dev.deepu.fast.core.model.UnsupportedRow
import dev.deepu.fast.core.model.UserMessageRow
import dev.deepu.fast.core.net.WireJson
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.longOrNull

class RowHashTest {
  @Test
  fun theRevisionHashIsTheSameInEveryProcess() {
    assertEquals(4_168_073_622_899_569_145L, RowHash.of(UnsupportedRow("row-1", null, 0, ItemId("i1"), "notification", "Row 1")))
  }

  @Test
  fun everyRenderedFieldChangesTheRevision() {
    val rows =
      listOf("settled-turn.json", "live-turn.json", "never-folds.json", "stopped-then-new.json", "subagents.json")
        .flatMap { DefaultFeedDeriver().derive(FeedFixtures.load(it), null).rows } +
        UserMessageRow("user:x", "run-fold:r1", 0, MessageId("x"), "hi", listOf(AttachmentChip("a", "a.png", "image/png", true)), 5, Delivery.Sent)
    var checked = 0
    for (row in rows) {
      val json = WireJson.encodeToJsonElement(FeedRow.serializer(), row)
      val base = RowHash.of(row)
      for (variant in perturbations(json)) {
        val changed = runCatching { WireJson.decodeFromJsonElement(FeedRow.serializer(), variant) }.getOrNull() ?: continue
        if (changed == row || withoutRevision(changed) == withoutRevision(row)) continue
        assertNotEquals(base, RowHash.of(changed), "${row.key}: $variant")
        checked++
      }
    }
    assertTrue(checked > 200, "only $checked field variants checked")
  }

  private fun withoutRevision(row: FeedRow) = WireJson.encodeToJsonElement(FeedRow.serializer(), row).let { (it as JsonObject) - "revision" }

  private fun perturbations(element: JsonElement): List<JsonElement> =
    when (element) {
      is JsonObject ->
        element.entries.filter { it.key != "type" && it.key != "revision" }.flatMap { (key, value) ->
          perturbations(value).map { JsonObject(element + (key to it)) }
        }
      is JsonArray ->
        element.indices.flatMap { index -> perturbations(element[index]).map { JsonArray(element.toMutableList().also { list -> list[index] = it }) } } +
          (if (element.isEmpty()) emptyList() else listOf(JsonArray(element.dropLast(1))))
      is JsonNull -> listOf(JsonPrimitive("x"), JsonPrimitive(1))
      is JsonPrimitive ->
        when {
          element.isString -> listOfNotNull(JsonPrimitive(element.content + "x"), JsonNull)
          element.booleanOrNull != null -> listOf(JsonPrimitive(!element.booleanOrNull!!))
          element.longOrNull != null -> listOf(JsonPrimitive(element.longOrNull!! + 1), JsonNull)
          else -> emptyList()
        }
    }
}
