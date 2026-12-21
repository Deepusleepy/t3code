package dev.deepu.fast.core.present

import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals

class PersistentSortedListTest {
  private val order = Comparator<String> { a, b -> a.compareTo(b) }

  @Test
  fun insertReplaceRemoveAndPrefixMatchReferenceAcrossSplitsAndMerges() {
    val rng = Random(42)
    val ref = ArrayList<String>()
    var list = PersistentSortedList.empty<String>()

    for (i in 0 until 600) {
      val item = "k-${rng.nextInt(100_000).toString().padStart(6, '0')}-$i"
      list = list.insert(item, order)
      ref.add(item)
    }
    ref.sortWith(order)
    assertEquals(ref, list.toList())

    for (step in 0 until 200) {
      val idx = rng.nextInt(ref.size)
      val old = ref[idx]
      val samePos = step % 2 == 0
      val next = if (samePos) old else "k-${rng.nextInt(100_000).toString().padStart(6, '0')}-r$step"
      list = list.replace(old, next, order)
      ref[idx] = next
      if (!samePos) ref.sortWith(order)
    }
    assertEquals(ref, list.toList())

    for (cut in listOf("k-000000", "k-250000", "k-500000", "k-999999")) {
      val expected = ref.count { it <= cut }
      assertEquals(expected, list.prefixCount { it <= cut })
    }

    val snapshotBeforeDeletes = list
    val expectedBeforeDeletes = ref.toList()
    while (ref.isNotEmpty()) {
      val idx = rng.nextInt(ref.size)
      val victim = ref.removeAt(idx)
      list = list.remove(victim, order)
      if (ref.size % 50 == 0) assertEquals(ref, list.toList())
    }
    assertEquals(0, list.size)
    assertEquals(expectedBeforeDeletes, snapshotBeforeDeletes.toList())
  }
}
