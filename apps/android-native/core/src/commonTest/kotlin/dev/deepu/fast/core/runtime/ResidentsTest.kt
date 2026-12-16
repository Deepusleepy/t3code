package dev.deepu.fast.core.runtime

import dev.deepu.fast.core.EnvironmentId
import dev.deepu.fast.core.Owner
import dev.deepu.fast.core.ThreadId
import dev.deepu.fast.core.engine.Demand
import dev.deepu.fast.core.engine.DemandLevel
import dev.deepu.fast.core.engine.EngineBounds
import dev.deepu.fast.core.engine.Resident
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class ResidentsTest {
  private class Host(env: String) {
    val owner = Owner(EnvironmentId(env), 1)
    val held = ArrayList<Resident>()
    val evicted = ArrayList<String>()
    var trimmed: ThreadId? = null

    fun retained(id: String, idleSinceMs: Long, bytes: Long = 10) {
      held += Resident(ThreadId(id), DemandLevel.Retained, idleSinceMs, bytes)
    }

    fun onScreen(id: String, bytes: Long = 10) {
      held += Resident(ThreadId(id), DemandLevel.Foreground, 0, bytes)
    }
  }

  private class Process(private val bounds: EngineBounds) {
    private val hosts = HashMap<Owner, Host>()
    val residents = Residents(bounds) { owner -> settle(hosts.getValue(owner)) }

    fun host(env: String): Host = Host(env).also { hosts[it.owner] = it }

    fun settle(host: Host) {
      val plan =
        Demand.settle(host.owner, residents, NOW, bounds, { host.held.toList() }) { thread ->
          host.held.removeAll { it.thread == thread }.also { removed -> if (removed) host.evicted += thread.value }
        }
      host.trimmed = plan.trim
    }
  }

  @Test
  fun openingAThreadOnOneHostEvictsTheOtherHostsOldestRetainedThreadAndTrimsNothingOfItsOwn() {
    val process = Process(EngineBounds(maxResident = 6, maxModelBytes = 1_000, minThreadBytes = 0, retainedMs = LONG))
    val other = process.host("other")
    val opening = process.host("opening")
    other.retained("b1", idleSinceMs = 100, bytes = 600)
    opening.retained("a1", idleSinceMs = 300)
    process.settle(other)
    process.settle(opening)

    opening.onScreen("a2", bytes = 500)
    process.settle(opening)

    assertEquals(listOf("b1"), other.evicted)
    assertEquals(emptyList(), opening.evicted)
    assertNull(opening.trimmed)
    assertEquals(0, process.residents.overflows)
  }

  @Test
  fun theSecondOldestRetainedThreadIsEvictedWhereverItLives() {
    val process = Process(EngineBounds(maxResident = 3, retainedMs = LONG))
    val first = process.host("first")
    val second = process.host("second")
    first.retained("a1", idleSinceMs = 100)
    second.retained("b1", idleSinceMs = 200)
    first.retained("a2", idleSinceMs = 300)
    process.settle(first)
    process.settle(second)

    first.onScreen("a3")
    first.onScreen("a4")
    process.settle(first)

    assertEquals(listOf("a1"), first.evicted)
    assertEquals(listOf("b1"), second.evicted)
    assertEquals(listOf("a2", "a3", "a4"), first.held.map { it.thread.value })
  }

  @Test
  fun overTheCapWithNothingRetainedAnywhereEvictsNothingAndIsCounted() {
    val process = Process(EngineBounds(maxResident = 1, retainedMs = LONG))
    val first = process.host("first")
    val second = process.host("second")
    first.onScreen("a1")
    second.onScreen("b1")
    process.settle(first)
    process.settle(second)

    assertEquals(emptyList(), first.evicted + second.evicted)
    assertEquals(1, process.residents.overflows)
  }

  private companion object {
    const val NOW = 1_000L
    const val LONG = 1_000_000L
  }
}
