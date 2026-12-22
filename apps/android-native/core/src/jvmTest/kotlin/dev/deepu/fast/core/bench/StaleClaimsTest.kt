package dev.deepu.fast.core.bench

import kotlin.test.Test
import kotlin.test.assertEquals

/** Adds up how long the screen called itself current while it was behind, from [fromNs] on. */
internal class StaleClaims(private val fromNs: Long) {
  private var sinceNs: Long? = null
  private var totalNs = 0L

  @Synchronized
  fun shows(atNs: Long, claimsWhileBehind: Boolean) {
    totalNs += openUntil(atNs)
    sinceNs = atNs.takeIf { claimsWhileBehind }
  }

  @Synchronized
  fun totalMs(untilNs: Long): Double = (totalNs + openUntil(untilNs)) / 1e6

  private fun openUntil(atNs: Long): Long = sinceNs?.let { (atNs - maxOf(it, fromNs)).coerceAtLeast(0L) } ?: 0L
}

class StaleClaimsTest {
  private fun ms(value: Long) = value * 1_000_000L

  @Test
  fun aStaleScreenCarriedOverCountsUntilItIsReplaced() {
    val claims = StaleClaims(fromNs = ms(100))
    claims.shows(ms(10), claimsWhileBehind = true)
    claims.shows(ms(600), claimsWhileBehind = false)
    assertEquals(500.0, claims.totalMs(ms(900)))
  }

  @Test
  fun onlyTheTimeSpentClaimingCounts() {
    val claims = StaleClaims(fromNs = 0L)
    claims.shows(ms(10), claimsWhileBehind = true)
    claims.shows(ms(30), claimsWhileBehind = false)
    claims.shows(ms(500), claimsWhileBehind = true)
    assertEquals(120.0, claims.totalMs(ms(600)))
  }
}
