package dev.deepu.fast.core.lane.wire

import dev.deepu.fast.core.net.WireJson
import dev.deepu.fast.core.testing.Golden
import dev.deepu.fast.core.wire.JsonReader
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

internal class PlainCase<T>(val name: String, val read: ((JsonReader) -> T)?, val write: ((T, StringBuilder) -> Unit)?, val expected: T)

class PlainWireTest {
  @Test
  fun everyPickedTypeReadsWhatUpstreamEncodesAndWritesWhatUpstreamDecodes() {
    assertTrue(PLAIN_CASES.size >= 11)
    for (case in PLAIN_CASES) check(case)
  }

  @Test
  fun aStatusThisBuildDoesNotKnowReadsAsUnknownAndTheRestStillReads() {
    val text = Golden.text("plain/HostConfig").replace("\"status\":\"warning\"", "\"status\":\"rebooting\"")
    val config = HostConfig.read(JsonReader(text))
    assertEquals(listOf(ProviderStatus.Ready, ProviderStatus.Unknown), config.providers.map { it.status })
    assertEquals("Sign in to Claude", config.providers[1].unavailableReason)
  }

  private fun <T> check(case: PlainCase<T>) {
    val pruned = Golden.text("plain/${case.name}.pruned")
    if (case.read != null) {
      val expected = case.expected
      val full = if (expected is HostConfig) expected.copy(settings = expected.settings.copy(
        threadGroupsEnabled = false, backgroundCompactionEnabled = false, promptSuggestionsEnabled = false,
        sidebarAutoSettleOnMerge = true, sidebarAutoSettleKeepPullRequests = false, sidebarAutoSettleAfterDays = "7",
        guestSharingEnabled = false,
      )) else expected
      assertEquals(full, case.read(JsonReader(Golden.text("plain/${case.name}"))), "${case.name} from the full encoding")
      assertEquals(case.expected, case.read(JsonReader(pruned)), "${case.name} from the pruned encoding")
    }
    if (case.write != null) {
      val written = StringBuilder().also { case.write(case.expected, it) }.toString()
      assertEquals(WireJson.parseToJsonElement(pruned), WireJson.parseToJsonElement(written), "${case.name} as written")
    }
  }
}
