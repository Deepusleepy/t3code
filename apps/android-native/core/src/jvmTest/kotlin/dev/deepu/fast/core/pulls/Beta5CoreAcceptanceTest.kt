package dev.deepu.fast.core.pulls

import dev.deepu.fast.core.fakehost.Reply
import dev.deepu.fast.core.runtime.CoreRig
import dev.deepu.fast.core.runtime.LinkStatus
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.*
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test
import kotlin.test.*

class Beta5CoreAcceptanceTest {
  private val method = "pullRequests.list"
  private val page = Json.parseToJsonElement(listJson).jsonObject

  @Before fun enabled() = assumeTrue(System.getProperty("fast.verifyBeta5Acceptance") == "true")

  private fun exercise(read: Boolean = true, check: CoreRig.(PullRequestsStore) -> Unit) = runTest {
    val rig = CoreRig(this)
    rig.host.latencyMs = 0
    if (!read) rig.world.scopes = "settings:write"
    rig.start()
    rig.pair()
    rig.pass()
    assertEquals(LinkStatus.Online, rig.core.environments.value.single().link)
    val store = rig.core.pullRequests(backgroundScope)
    try {
      rig.check(store)
      rig.assertQuiet()
    } finally {
      store.close()
      rig.kill()
    }
  }

  @Test fun leavingAndReturningKeepsTheOriginalListing() = exercise { store ->
    val interrupts = mutableListOf<String>()
    host.onClientWrite = { text ->
      val frame = Json.parseToJsonElement(text)
      for (item in frame as? JsonArray ?: listOf(frame)) {
        if (item.jsonObject["_tag"]?.jsonPrimitive?.content == "Interrupt")
          interrupts += item.jsonObject.getValue("requestId").jsonPrimitive.content
      }
    }
    host.onCall(method) { Reply.Success(page) }
    host.faults.delay(800) { it.requestId == host.requestsFor(method).firstOrNull()?.id && it.tag == "Exit" }
    store.open()
    pass(200)
    val first = host.requestsFor(method).single()
    assertTrue(store.state.value.loading.isNotEmpty())
    store.exit()
    pass(200)
    store.open()
    pass(400)
    val requests = host.requestsFor(method).map { it.id }
    val state = store.state.value
    val rows = state.rows().map { it.entry.ref.key.number }
    assertTrue(first.id !in interrupts && requests == listOf(first.id) && state.loading.isEmpty() &&
      state.problems.isEmpty() && rows == listOf(7),
      "At 800ms: requests=$requests, interrupted=$interrupts, loading=${state.loading}, errors=${state.problems}, rows=$rows")
  }

  private fun partial(withRows: Boolean) = exercise { store ->
    val result = JsonObject(page + mapOf(
      "errors" to Json.parseToJsonElement("""[{"projectId":"other","projectTitle":"Other","message":"Provider unavailable"}]"""),
      "entries" to if (withRows) page.getValue("entries") else JsonArray(emptyList()),
    ))
    host.onCall(method) {
      Reply.Fail(buildJsonObject {
        put("_tag", "PullRequestOperationError")
        put("operation", "list")
        put("detail", "Provider unavailable")
        put("listResult", result)
      })
    }
    store.open()
    settle()
    val state = store.state.value
    val source = state.sources.singleOrNull()
    val errors = source?.page?.errors?.map { it.projectId?.value }
    assertTrue(state.loading.isEmpty() && errors == listOf("other") &&
      state.rows().map { it.entry.title } == if (withRows) listOf("Fix \"quotes\"") else emptyList(),
      "Nested listResult lost: rows=${state.rows().size}, project errors=$errors, host errors=${state.problems}")
  }

  @Test fun partialProviderErrorPreservesReadableRows() = partial(true)
  @Test fun noReadableProjectsPreservesProviderFailures() = partial(false)

  @Test fun missingReadScopeExplainsWhyThereAreNoRows() = exercise(read = false) { store ->
    store.open()
    settle()
    val state = store.state.value
    assertTrue(host.requestsFor(method).isEmpty() && state.loading.isEmpty() &&
      state.problems[core.environments.value.single().id] == PullRequestProblem.Denied,
      "Connected without orchestration:read: loading=${state.loading}, errors=${state.problems}")
  }

  @Test fun unansweredListingStopsLoadingAndCanBeRetried() = exercise { store ->
    host.onCall(method) { Reply.Silent }
    store.open()
    settle()
    assertEquals(1, host.requestsFor(method).size)
    assertTrue(store.state.value.loading.isNotEmpty())
    pass(31_000)
    val state = store.state.value
    host.onCall("pullRequests.invalidate") { Reply.Success(JsonNull) }
    host.onCall(method) { Reply.Success(page) }
    store.refresh()
    pass()
    val retried = store.state.value
    assertTrue(state.loading.isEmpty() && state.problems.containsKey(core.environments.value.single().id) &&
      retried.rows().size == 1 && retried.problems.isEmpty() && retried.loading.isEmpty(),
      "Timeout: loading=${state.loading}, errors=${state.problems}, retry rows=${retried.rows().size}")
  }
}
