package dev.deepu.fast.core.pulls

import dev.deepu.fast.core.fakehost.FakeWorld
import dev.deepu.fast.core.net.HttpRequest
import dev.deepu.fast.core.net.HttpResponse
import dev.deepu.fast.core.fakehost.Reply
import dev.deepu.fast.core.runtime.T3Core
import dev.deepu.fast.core.runtime.paired
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json

class DelegatedPullsTest {
  @Test fun filesUseTheVerifiedPairedRouteAndItsProof() = runTest {
    val rig = paired()
    rig.host.latencyMs = 0
    rig.host.onCall("pullRequests.list") { Reply.Success(Json.parseToJsonElement(listJson)) }
    rig.host.onCall("pullRequests.detail") { Reply.Success(Json.parseToJsonElement(detailJson)) }
    val requests = mutableListOf<HttpRequest>()
    rig.host.onHttp {
      requests.add(it)
      HttpResponse(200, """{"patch":"","nextCursor":"more"}""")
    }
    val store = rig.core.pullRequests(backgroundScope)
    store.open()
    rig.settle()
    store.select(store.state.value.rows().single().entry.ref)
    rig.settle()
    assertTrue(requests.isEmpty())
    store.files()
    rig.settle()
    val request = requests.single()
    assertEquals(FakeWorld.ORIGIN + "/api/pull-requests/diff", request.url)
    assertEquals("POST", request.method)
    assertTrue(request.headers.any { it.first == "Authorization" && it.second.startsWith("DPoP ") })
    assertTrue(request.headers.any { it.first == "DPoP" })
    assertEquals("more", store.state.value.selected?.diff?.nextCursor)
    store.close()
    rig.assertQuiet()
  }

  @Test fun wrappedCoreUsesThePairedSocketOnlyOnDemandAndPurgesOnDetailDenial() = runTest {
    val rig = paired()
    rig.host.latencyMs = 0
    val core = object : T3Core by rig.core {}
    rig.host.onCall("pullRequests.list") { Reply.Success(Json.parseToJsonElement(listJson)) }
    rig.host.denied = setOf("pullRequests.detail")
    val store = core.pullRequests(backgroundScope)
    rig.settle()
    assertTrue(rig.host.requestsFor("pullRequests.list").isEmpty())
    store.open()
    rig.settle()
    assertEquals(1, rig.host.requestsFor("pullRequests.list").size)
    val ref = store.state.value.rows().single().entry.ref
    assertEquals(core.environments.value.single().id, ref.environment)
    store.select(ref)
    rig.settle()
    assertEquals(PullRequestProblem.Denied, store.state.value.problems[ref.environment])
    assertTrue(store.state.value.sources.isEmpty())
    assertNull(store.state.value.selected)
    store.close()
    rig.assertQuiet()
  }
}
