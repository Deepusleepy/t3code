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
}
