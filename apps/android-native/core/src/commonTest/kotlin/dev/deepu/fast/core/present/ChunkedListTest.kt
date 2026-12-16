package dev.deepu.fast.core.present

import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertSame
import kotlin.test.assertTrue

class ChunkedListTest {
  @Test
  fun everyOperationReadsLikeAnArrayListAtEverySize() {
    for (size in listOf(0, 1, 63, 64, 65, 127, 128, 129, 3_000)) {
      val random = Random(size)
      var list = ChunkedList.of(List(size) { "v$it" })
      val model = ArrayList(List(size) { "v$it" })
      assertEquals<List<String>>(model, list)
      repeat(400) { step ->
        when (random.nextInt(4)) {
          0 -> if (model.isNotEmpty()) {
            val index = random.nextInt(model.size)
            model[index] = "s$step"
            list = list.set(index, "s$step")
          }
          1 -> {
            model.add("p$step")
            list = list.plus("p$step")
          }
          2 -> {
            val from = random.nextInt(model.size + 1)
            val tail = List(random.nextInt(140)) { "t$step-$it" }
            while (model.size > from) model.removeAt(model.size - 1)
            model.addAll(tail)
            list = list.withTail(from, tail)
          }
          else -> {
            if (model.isNotEmpty()) {
              val index = random.nextInt(model.size)
              assertEquals(model[index], list[index])
            }
          }
        }
        assertEquals(model.size, list.size, "size $size step $step")
      }
      assertEquals<List<String>>(model, list)
      assertEquals(model.toList(), list.toList())
      assertEquals(model.indexOf(model.lastOrNull()), list.indexOf(model.lastOrNull()))
    }
  }

  @Test
  fun aWriteLeavesTheListItCameFromAsItWas() {
    val source = ChunkedList.of(List(200) { it })
    val before = source.toList()
    source.set(150, -1)
    source.plus(-2)
    source.withTail(10, listOf(-3))
    assertEquals(before, source)
  }

  @Test
  fun aListEqualsItsSetSiblingOnlyWhenTheSetValueIsEqual() {
    val rows = List(3_000) { Row("r$it") }
    val list = ChunkedList.of(rows)
    val same = list.set(2_990, Row("r2990"))
    val changed = list.set(2_990, Row("other"))
    assertEquals(list, same)
    assertNotEquals(list, changed)
    assertNotEquals(list, list.set(3, Row("other")))
    assertEquals<List<Row>>(rows, list)
    assertEquals<List<Row>>(list, rows)
    assertFalse(list == list.plus(Row("extra")))
    assertTrue(ChunkedList.empty<Row>() == ChunkedList.of(emptyList<Row>()))
    assertSame(list, list)
  }

  @Test
  fun anIndexOutsideTheListIsRefused() {
    val list = ChunkedList.of(List(65) { it })
    assertFailsWith<IndexOutOfBoundsException> { list[65] }
    assertFailsWith<IndexOutOfBoundsException> { list[-1] }
    assertFailsWith<IndexOutOfBoundsException> { list.set(65, 0) }
    assertFailsWith<IndexOutOfBoundsException> { list.withTail(66, emptyList()) }
  }

  private data class Row(val key: String)
}
