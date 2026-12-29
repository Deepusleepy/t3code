package dev.deepu.fast.core.details

import dev.deepu.fast.core.RunId
import dev.deepu.fast.core.domain.*
import dev.deepu.fast.core.facts.ModelFacts
import dev.deepu.fast.core.facts.ProviderFacts
import kotlin.test.*

class ThreadInfoTest {
  @Test
  fun onlyTheRunReportingAnActiveListCanOwnItsRunningStep() {
    val first = RunId("first")
    val next = RunId("next")
    val steps = listOf(PlanStep("1", "Past", "completed"), PlanStep("2", "Current", "running"))
    val details = ThreadDetails("provider", ContextUsage(30, null), listOf(TodoList(first, next, steps)))
    assertEquals("Current", details.runningStep(next))
    assertNull(details.runningStep(first))
    assertNull(details.runningStep(null))
    assertEquals("Current", details.copy(plans = listOf(TodoList(first, null, steps))).runningStep(first))
  }

  @Test
  fun windowsRespectTheSelectedInstanceItsModelAliasesAndSubprovider() {
    val model = ModelFacts("m/a", "A", null, "m", true, false, false, listOf("auto"))
    val provider = ProviderFacts("one", "driver", "Driver", true, true, null, emptyList(), false, listOf(model))
    val window = UsageWindow("1", "daily", "Daily", listOf("m/a"), listOf("m"), 25.0, null)
    val limits = UsageLimits("", false, null, null, listOf(window, window.copy(providerIds = listOf("two")), window.copy(modelIds = listOf("other"))))
    assertEquals(listOf(window), limits.forModel(provider, "auto").windows)
    assertTrue(limits.forModel(provider, null).windows.isEmpty())
  }

  @Test
  fun mirroredVolumesStaySeparateAndFallbackIsOnlyUsedWithoutDisks() {
    val disk = HostDisk("/", 80, 100, true, false)
    val load = HostResources(1, null, 10, 20, listOf(disk, disk.copy(mount = "/mnt/c", isWslDrive = true)), 30, 50)
    assertEquals(load.disks, load.volumes)
    assertEquals(30L, load.copy(disks = emptyList()).volumes.single().freeBytes)
    assertTrue(load.copy(disks = emptyList(), diskTotalBytes = null).volumes.isEmpty())
  }
}
