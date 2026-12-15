package dev.deepu.fast.core.present

import kotlin.test.Test
import kotlin.test.assertTrue

class RevisionsTest {
  @Test
  fun everyRevisionIsAboveTheOneBefore() {
    var last = Revisions.next()
    repeat(1_000) {
      val next = Revisions.next()
      assertTrue(next > last)
      last = next
    }
  }
}
