package dev.deepu.fast.core.domain

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

class RecordMapTest {
  @Test
  fun updatesLeaveEarlierVersionsUntouched() {
    var map = RecordMap.empty<String>()
    val versions = ArrayList<RecordMap<String>>()
    for (index in 0 until 200) {
      map = map.put("id$index", "v$index")
      versions.add(map)
    }
    assertEquals(200, map.size)
    versions.forEachIndexed { index, held ->
      assertEquals(index + 1, held.size)
      assertEquals("v$index", held["id$index"])
      assertNull(held["id${index + 1}"])
    }
    val replaced = map.put("id7", "new")
    assertEquals("v7", map["id7"])
    assertEquals("new", replaced["id7"])
    assertEquals(200, replaced.size)
  }

  @Test
  fun iterationFollowsFirstInsertionAndSeesTheLatestValue() {
    var map = RecordMap.empty<String>()
    for (index in 0 until 80) map = map.put("id$index", "v$index")
    map = map.put("id3", "changed").put("id79", "last")
    val seen = ArrayList<String>()
    map.forEach { seen.add(it) }
    assertEquals(80, seen.size)
    assertEquals("changed", seen[3])
    assertEquals("last", seen[79])
    assertEquals((0 until 80).map { "id$it" }, map.toMap().keys.toList())
    assertTrue(map.any { it == "changed" })
    assertFalse(map.any { it == "v3" })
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
    assertSame(RecordMap.empty<Int>(), RecordMap.owning(emptyMap<String, Int>()))
  }

  @Test
  fun removeAndReinsertPreservesInsertionOrderAcrossBaseAndOverlay() {
    var map = RecordMap.owning(linkedMapOf("a" to 1, "b" to 2, "c" to 3))
    map = map.put("d", 4).remove("a").put("a", 10).put("b", 20)
    assertEquals(listOf("b", "c", "d", "a"), map.toMap().keys.toList())
    val values = ArrayList<Int>()
    map.forEach { values.add(it) }
    assertEquals(listOf(20, 3, 4, 10), values)
    assertTrue(map.any { it == 10 })
    assertFalse(map.any { it == 1 })
    assertEquals(4, map.size)

    val removedOverlay = map.remove("d").put("d", 40)
    assertEquals(listOf("b", "c", "a", "d"), removedOverlay.toMap().keys.toList())
    assertEquals(40, removedOverlay["d"])
    assertEquals(4, map["d"])
  }

  @Test
  fun removingTheLastRecordGivesTheCanonicalEmptyMap() {
    var map = RecordMap.owning(LinkedHashMap((0 until 256).associate { "k$it" to it }))
    for (i in 0 until 256) map = map.put("k$i", -i)
    for (i in 0 until 256) map = map.remove("k$i")
    assertSame(RecordMap.empty(), map)
    assertSame(RecordMap.empty(), RecordMap.empty<Int>().put("a", 1).remove("a"))
  }

  @Test
  fun hashCollisionsAndLargeOverlaysStayPersistent() {
    val colliding = listOf("AaAa", "AaBB", "BBAa", "BBBB")
    assertEquals(1, colliding.map { it.hashCode() }.toSet().size)
    var map = RecordMap.empty<Int>()
    colliding.forEachIndexed { index, key -> map = map.put(key, index) }
    colliding.forEachIndexed { index, key -> assertEquals(index, map[key]) }
    val updated = map.put("AaBB", 99).remove("BBAa")
    assertEquals(1, map["AaBB"])
    assertEquals(2, map["BBAa"])
    assertEquals(99, updated["AaBB"])
    assertNull(updated["BBAa"])
    assertEquals(3, updated.size)

    var large = RecordMap.owning(linkedMapOf("seed-0" to -1, "seed-1" to -2))
    for (i in 0 until 600) large = large.put("k-$i", i)
    for (i in 0 until 600 step 3) large = large.put("k-$i", i * 10)
    for (i in 0 until 600 step 5) large = large.remove("k-$i")
    assertEquals(602 - 120, large.size)
    assertEquals(-1, large["seed-0"])
    for (i in 0 until 600) {
      val expected =
        when {
          i % 5 == 0 -> null
          i % 3 == 0 -> i * 10
          else -> i
        }
      assertEquals(expected, large["k-$i"])
    }
  }

  @Test
  fun recentLayerUpdatesThroughFullCapacityPreserveOrderAndProbes() {
    val keys = RecordMap.RECENT_CAP + 72
    val base = RecordMap.owning(LinkedHashMap((0 until keys).associate { "k$it" to it }))
    var map = base
    for (i in 0 until RecordMap.RECENT_CAP) map = map.put("k$i", i + 1000)
    for (i in 0 until RecordMap.RECENT_CAP) assertEquals(i + 1000, map["k$i"])
    assertEquals(keys, map.size)
    assertEquals(RecordMap.RECENT_CAP, map["k${RecordMap.RECENT_CAP}"])
    val seen = ArrayList<Int>(keys)
    map.forEach { seen.add(it) }
    assertEquals((0 until keys).map { if (it < RecordMap.RECENT_CAP) it + 1000 else it }, seen)
    assertTrue(map.any { it == 1000 })
    assertTrue(map.any { it == 1000 + RecordMap.RECENT_CAP - 1 })
    assertFalse(map.any { it == 0 })
    assertEquals(0, base["k0"])

    val folded = map.put("k${RecordMap.RECENT_CAP}", 9999)
    assertEquals(9999, folded["k${RecordMap.RECENT_CAP}"])
    assertEquals(1000 + RecordMap.RECENT_CAP - 1, folded["k${RecordMap.RECENT_CAP - 1}"])
    assertEquals(RecordMap.RECENT_CAP, map["k${RecordMap.RECENT_CAP}"])
  }

  @Test
  fun removeAllPreservesOrderAndPersistenceAcrossBaseAndRecentLayer() {
    val base = RecordMap.owning(linkedMapOf("a" to 1, "b" to 2, "c" to 3, "d" to 4))
    val withRecent = base.put("b", 20).put("e", 5).put("f", 6)
    assertSame(withRecent, withRecent.removeAll(emptySet()))
    assertSame(withRecent, withRecent.removeAll(setOf("missing-1", "missing-2")))
    assertSame(RecordMap.empty(), withRecent.removeAll(setOf("a", "b", "c", "d", "e", "f", "extra")))

    val trimmed = withRecent.removeAll(setOf("a", "d", "e", "missing"))
    assertEquals(listOf("b", "c", "f"), trimmed.toMap().keys.toList())
    assertEquals(listOf(20, 3, 6), trimmed.toMap().values.toList())
    assertEquals(3, trimmed.size)
    assertEquals(6, withRecent.size)
    assertEquals(1, withRecent["a"])
    assertEquals(5, withRecent["e"])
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
    val removedIds = HashSet<String>()
    assertTrue(previous.remove("id1").forEachPutSince(previous) { removedIds.add(it) })
    assertEquals(setOf("id1"), removedIds)
    val singleUpdated = previous.put("id2", "one-edit")
    val editedIds = ArrayList<String>()
    assertTrue(singleUpdated.forEachPutSince(previous) { editedIds.add(it) })
    assertEquals(listOf("id2"), editedIds)
  }
}
