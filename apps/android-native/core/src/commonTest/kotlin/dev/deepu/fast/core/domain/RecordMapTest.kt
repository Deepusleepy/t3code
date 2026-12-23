package dev.deepu.fast.core.domain

import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertSame
import kotlin.test.assertTrue

class RecordMapTest {
  @Test
  fun everyOperationReadsLikeALinkedHashMapAndLeavesEarlierVersionsAsTheyWere() {
    val colliding = listOf("AaAa", "AaBB", "BBAa", "BBBB")
    assertEquals(1, colliding.map { it.hashCode() }.toSet().size)
    for (size in listOf(0, 2, RecordMap.RECENT_CAP, RecordMap.RECENT_CAP + 72, 600)) {
      val random = Random(size)
      val ids = colliding + List(size + 40) { "k$it" }
      val model = LinkedHashMap((0 until size).associate { "k$it" to it })
      var map = RecordMap.owning(LinkedHashMap(model))
      val versions = arrayListOf(map to model.toMap())
      repeat(1_500) { step ->
        val id = ids.random(random)
        when (random.nextInt(20)) {
          in 0..13 -> {
            model[id] = step
            map = map.put(id, step)
          }
          in 14..18 -> {
            model.remove(id)
            map = map.remove(id)
          }
          else -> {
            val gone = List(random.nextInt(8)) { ids.random(random) }.toSet()
            model.keys.removeAll(gone)
            map = map.removeAll(gone)
          }
        }
        assertEquals(model[id], map[id], "size $size step $step")
        if (step % 25 == 0) versions += map to model.toMap()
      }
      for ((held, expected) in versions) assertReads(expected, held, ids)
    }
  }

  private fun assertReads(expected: Map<String, Int>, held: RecordMap<Int>, ids: List<String>) {
    assertEquals(expected.size, held.size)
    assertEquals(expected.toList(), held.toMap().toList())
    val seen = ArrayList<Int>()
    held.forEach { seen += it }
    assertEquals(expected.values.toList(), seen)
    for (id in ids) {
      assertEquals(expected[id], held[id])
      assertEquals(id in expected, id in held)
    }
    assertEquals(expected.values.any { it % 7 == 3 }, held.any { it % 7 == 3 })
  }

  @Test
  fun removalAndEqualityAreByContent() {
    val base = RecordMap.owning(linkedMapOf("a" to 1, "b" to 2))
    val built = RecordMap.empty<Int>().put("b", 2).put("a", 1)
    assertEquals(base, built)
    assertEquals(base.hashCode(), built.hashCode())
    val removed = built.remove("a")
    assertEquals(1, removed.size)
    assertFalse("a" in removed)
    assertTrue("a" in built)
    assertSame(removed, removed.remove("missing"))
    assertSame(built, built.removeAll(emptySet()))
    assertSame(built, built.removeAll(setOf("missing", "gone")))
    assertSame(RecordMap.empty(), built.removeAll(setOf("a", "b", "extra")))
    assertSame(RecordMap.empty(), removed.remove("b"))
    assertSame(RecordMap.empty<Int>(), RecordMap.owning(emptyMap<String, Int>()))
  }

  @Test
  fun putsSinceAnEarlierVersionNameEveryChangedIdUntilTheMapFolds() {
    var map = RecordMap.empty<String>()
    for (index in 0 until 50) map = map.put("id$index", "v$index")
    var previous = map
    for (round in 0 until 200) {
      val next = previous.put("id${round % 70}", "r$round").let { if (round % 9 == 0) it.put("new$round", "n") else it }
      val named = HashSet<String>()
      if (next.forEachPutSince(previous) { named.add(it) }) {
        val before = previous.toMap()
        val after = next.toMap()
        for (id in before.keys + after.keys) if (before[id] != after[id]) assertTrue(id in named, "round $round missed $id")
      }
      previous = next
    }
    assertTrue(previous.forEachPutSince(previous) { error("no ids for the same map") })
    assertFalse(previous.remove("id1").forEachPutSince(previous) { })
  }
}
