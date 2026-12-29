package dev.deepu.fast.core.domain

import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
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

  @Test
  fun putAllPreservesOrderAcrossSmallLargeOverlappingAndDirtyRecentMaps() {
    val colliding = listOf("AaAa", "AaBB", "BBAa", "BBBB")
    val initial = LinkedHashMap<String, Int>()
    for (i in 0 until 20) initial["b$i"] = i
    for ((i, key) in colliding.withIndex()) initial[key] = 100 + i
    val base = RecordMap.owning(LinkedHashMap(initial))
    val dirtyModel = LinkedHashMap(initial)
    var dirty = base
    for (i in 0 until 5) {
      dirtyModel["b$i"] = 500 + i
      dirty = dirty.put("b$i", 500 + i)
    }
    for (i in 0 until 6) {
      dirtyModel["r$i"] = 600 + i
      dirty = dirty.put("r$i", 600 + i)
    }
    assertSame(dirty, dirty.putAll(emptyMap()))

    val smallBatch = linkedMapOf("b1" to 901, "r2" to 902, "AaBB" to 903, "s1" to 904, "s2" to 905)
    val smallExpected = LinkedHashMap(dirtyModel).apply { putAll(smallBatch) }
    val afterSmall = dirty.putAll(smallBatch)
    assertReads(smallExpected, afterSmall, (smallExpected.keys + listOf("missing")).toList())
    assertReads(dirtyModel, dirty, (dirtyModel.keys + listOf("s1", "s2")).toList())

    val largeBatch = LinkedHashMap<String, Int>()
    largeBatch["b2"] = 1002
    largeBatch["r3"] = 1003
    largeBatch["BBAa"] = 1004
    for (i in 0 until RecordMap.FOLD_NEW_AT + 16) largeBatch["n$i"] = 2000 + i
    val largeExpected = LinkedHashMap(dirtyModel).apply { putAll(largeBatch) }
    val afterLarge = dirty.putAll(largeBatch)
    assertReads(largeExpected, afterLarge, (largeExpected.keys + listOf("missing")).toList())
    assertReads(dirtyModel, dirty, (dirtyModel.keys + listOf("n0", "n1")).toList())

    val fromEmpty = RecordMap.empty<Int>().putAll(largeBatch)
    assertReads(largeBatch, fromEmpty, (largeBatch.keys + listOf("missing")).toList())
  }

  @Test
  fun removalsPreserveOrderHandleDuplicatesAndDirtyRecentEntriesAndLeaveEarlierVersionsUnchanged() {
    val colliding = listOf("AaAa", "AaBB", "BBAa", "BBBB")
    val baseModel = LinkedHashMap<String, Int>()
    for (i in 0 until 12) baseModel["b$i"] = i
    for ((i, key) in colliding.withIndex()) baseModel[key] = 100 + i
    val folded = RecordMap.owning(LinkedHashMap(baseModel))

    val newRecentModel = LinkedHashMap(baseModel)
    var newRecent = folded
    for (i in 0 until 4) {
      newRecentModel["r$i"] = 200 + i
      newRecent = newRecent.put("r$i", 200 + i)
    }

    val overwriteOnlyModel = LinkedHashMap(baseModel)
    var overwriteOnly = folded
    for (key in listOf("b0", "b5", "AaBB")) {
      overwriteOnlyModel[key] = 300
      overwriteOnly = overwriteOnly.put(key, 300)
    }

    val mixedModel = LinkedHashMap(overwriteOnlyModel)
    var mixed = overwriteOnly
    for (i in 0 until 4) {
      mixedModel["m$i"] = 400 + i
      mixed = mixed.put("m$i", 400 + i)
    }

    val cases = listOf(folded to baseModel, newRecent to newRecentModel, overwriteOnly to overwriteOnlyModel, mixed to mixedModel)
    for ((map, model) in cases) {
      val untouched = map.Removals()
      assertNull(untouched.remove("missing"))
      assertFalse("missing" in untouched)
      assertEquals(model.size, untouched.remaining)
      assertSame(map, untouched.build())

      val removals = map.Removals()
      val drop = listOf("b0", "b5", "AaBB", "BBBB", "r1", "m2", "missing").filter { it in model }
      val expected = LinkedHashMap(model)
      for (key in drop) {
        assertFalse(key in removals)
        assertEquals(expected.remove(key), removals.remove(key))
        assertTrue(key in removals)
        assertNull(removals.remove(key))
      }
      assertEquals(expected.size, removals.remaining)
      val built = removals.build()
      assertReads(expected, built, (model.keys + listOf("missing")).toList())
      assertReads(model, map, (model.keys + listOf("missing")).toList())

      val clearAll = map.Removals()
      for (key in model.keys) assertEquals(model[key], clearAll.remove(key))
      assertEquals(0, clearAll.remaining)
      assertSame(RecordMap.empty<Int>(), clearAll.build())
      assertReads(model, map, model.keys.toList())
    }
  }
}
