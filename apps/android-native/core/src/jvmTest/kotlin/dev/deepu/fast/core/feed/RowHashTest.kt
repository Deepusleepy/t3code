package dev.deepu.fast.core.feed

import dev.deepu.fast.core.ItemId
import dev.deepu.fast.core.MessageId
import dev.deepu.fast.core.RunId
import dev.deepu.fast.core.model.AttachmentChip
import dev.deepu.fast.core.model.Delivery
import dev.deepu.fast.core.model.FeedRow
import dev.deepu.fast.core.model.UnsupportedRow
import dev.deepu.fast.core.model.UserMessageRow
import java.lang.reflect.Modifier
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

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
      val base = RowHash.of(row)
      for (changed in perturbations(row)) {
        if (changed !is FeedRow) continue
        if (changed == row) continue
        assertNotEquals(base, RowHash.of(changed), "${row.key}: $changed")
        checked++
      }
    }
    assertTrue(checked > 200, "only $checked field variants checked")
  }

  private fun perturbations(value: Any?): List<Any?> {
    return when (value) {
      null -> listOf("x", 1, 1L, true)
      is String -> listOf(value + "x", if (value.isEmpty()) "a" else "")
      is Boolean -> listOf(!value)
      is Int -> listOf(value + 1)
      is Long -> listOf(value + 1L)
      is Enum<*> -> {
        val constants = value.javaClass.enumConstants
        if (constants.size > 1) listOf(constants[(value.ordinal + 1) % constants.size]) else emptyList()
      }
      is List<*> -> {
        val out = ArrayList<Any?>()
        for (i in value.indices) {
          for (variant in perturbations(value[i])) {
            val copy = value.toMutableList()
            copy[i] = variant
            out.add(copy)
          }
        }
        if (value.isNotEmpty()) out.add(value.dropLast(1))
        out
      }
      else -> {
        val cls = value.javaClass
        val fields = cls.declaredFields.filter { !Modifier.isStatic(it.modifiers) && !it.isSynthetic && it.name != "revision" }
        val ctor = cls.declaredConstructors.firstOrNull { c -> c.parameterCount == cls.declaredFields.count { !Modifier.isStatic(it.modifiers) && !it.isSynthetic } }
          ?: return emptyList()
        ctor.isAccessible = true
        val allFields = cls.declaredFields.filter { !Modifier.isStatic(it.modifiers) && !it.isSynthetic }
        allFields.forEach { it.isAccessible = true }
        val baseArgs = allFields.map { it.get(value) }.toTypedArray()
        val out = ArrayList<Any?>()
        for ((idx, field) in allFields.withIndex()) {
          if (field.name == "revision") continue
          val cur = baseArgs[idx]
          val variants = ArrayList<Any?>()
          if (cur != null && !field.type.isPrimitive) variants.add(null)
          when (field.type) {
            String::class.java -> variants.add(if (cur == null) "x" else "${cur}x")
            java.lang.Integer.TYPE, java.lang.Integer::class.java -> variants.add(((cur as? Int) ?: 0) + 1)
            java.lang.Long.TYPE, java.lang.Long::class.java -> variants.add(((cur as? Long) ?: 0L) + 1L)
            java.lang.Boolean.TYPE, java.lang.Boolean::class.java -> variants.add(!((cur as? Boolean) ?: false))
            ItemId::class.java -> variants.add(ItemId(((cur as? ItemId)?.value ?: "") + "x"))
            MessageId::class.java -> variants.add(MessageId(((cur as? MessageId)?.value ?: "") + "x"))
            RunId::class.java -> variants.add(RunId(((cur as? RunId)?.value ?: "") + "x"))
            else -> {
              if (cur != null) variants.addAll(perturbations(cur))
            }
          }
          for (v in variants) {
            if (v == null && field.type.isPrimitive) continue
            val args = baseArgs.copyOf()
            args[idx] = v
            runCatching { ctor.newInstance(*args) }.getOrNull()?.let(out::add)
          }
        }
        out
      }
    }
  }
}
