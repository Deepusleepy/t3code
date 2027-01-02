package dev.deepu.fast.core.verification

import dev.deepu.fast.core.EnvironmentId
import dev.deepu.fast.core.domain.ThreadReference
import dev.deepu.fast.core.domain.Timestamp
import dev.deepu.fast.core.fakehost.Reply
import dev.deepu.fast.core.pulls.listJson
import dev.deepu.fast.core.runtime.*
import dev.deepu.fast.core.testing.SoloInbox
import dev.deepu.fast.core.usage.UsageRange
import dev.deepu.fast.core.usage.usageMonitor
import kotlin.test.*
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json

class Beta6CoreAcceptanceTest {
  @Test fun startupHydratesLimitsFromSqliteWithoutOpeningUsageOrFetchingHistory() = runTest {
    val rig = paired()
    val range = UsageRange("2026-10-03", "2026-12-31", "UTC")
    val initial = rig.core.usageMonitor(range)
    initial.setVisible(true)
    rig.pass()
    val accounts = assertNotNull(initial.hosts.value.single().snapshot).accounts
    assertTrue(accounts.isNotEmpty())
    rig.host.refuseUpgrades = 503
    val core = rig.restart()
    val hydrated = core.usageMonitor(range)
    rig.pass()
    assertNotSame(initial, hydrated)
    assertSame(hydrated, core.usageMonitor(range))
    assertEquals(accounts, hydrated.hosts.value.single().snapshot?.accounts)
    assertTrue(rig.host.requestsFor("server.getUsageSummary").isEmpty())
    rig.assertQuiet()
  }

  @Test fun aPreloadedPullStillResolvesMissingCountsFromTheMatchingRef() = runTest {
    val rig = paired()
    val listing = listJson.replace("\"additions\":5,\"deletions\":2", "\"additions\":0,\"deletions\":0")
    rig.host.onCall("pullRequests.list") { Reply.Success(Json.parseToJsonElement(listing)) }
    val stats = "pullRequests.listStats"
    rig.host.onCall(stats) {
      Reply.Success(Json.parseToJsonElement("""{"stats":[
        {"projectId":"p","host":"github.com","repository":"org/other","number":7,"additions":800,"deletions":900},
        {"projectId":"p","host":"github.com","repository":"org/repo","number":7,"additions":38,"deletions":11}
      ]}"""))
    }
    rig.core.warmHostSnapshots()
    rig.pass(500)
    val store = rig.core.pullRequests(backgroundScope)
    assertFalse(store.state.value.rows().single().entry.statsLoaded)
    store.open()
    rig.pass()
    val request = rig.host.requestsFor(stats).single()
    assertTrue("org/repo" in request.payload.toString())
    val row = store.state.value.rows().single().entry
    assertTrue(row.statsLoaded)
    assertEquals(38 to 11, row.additions to row.deletions)
    val reopened = rig.core.pullRequests(backgroundScope)
    assertEquals(row, reopened.state.value.rows().single().entry)
    reopened.close()
    store.close()
    rig.assertQuiet()
  }

  @Test fun delegatedThreadsStayOutOfChatsWhenTheirParentDisappears() = runTest {
    val rig = paired()
    val parent = rig.ref(1)
    val child = rig.ref(2)
    val ordinary = rig.ref(3)
    val shell = assertNotNull(rig.core.shell(parent.environmentId)?.value?.state)
    val original = assertNotNull(shell.threads[parent.threadId.value])
    val delegate = assertNotNull(shell.threads[child.threadId.value])
    val chats = SoloInbox(parent.environmentId, "Laptop")
    val now = Timestamp(1_790_000_000_000L)
    val link = ThreadReference(parent.threadId, parent.environmentId, original.title)
    val threads = shell.threads.put(child.threadId.value, delegate.copy(delegatedFrom = link))
    for (state in listOf(
      threads,
      threads.put(parent.threadId.value, original.copy(archivedAt = now)),
      threads.put(parent.threadId.value, original.copy(deletedAt = now)),
      threads.remove(parent.threadId.value),
      threads.put(child.threadId.value, delegate.copy(delegatedFrom = link.copy(environmentId = EnvironmentId("disabled")))),
    )) {
      val rows = chats.present(shell.copy(threads = state), emptyList(), now.epochMs).map { it.ref }
      assertTrue(ordinary in rows)
      assertFalse(child in rows)
    }
    assertTrue(chats.present(shell, emptyList(), now.epochMs).any { it.ref == child })
    rig.assertQuiet()
  }
}
