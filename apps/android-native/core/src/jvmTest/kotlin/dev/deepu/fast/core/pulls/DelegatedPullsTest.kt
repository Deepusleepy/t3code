package dev.deepu.fast.core.pulls

import dev.deepu.fast.core.fakehost.FakeWorld
import dev.deepu.fast.core.net.HttpRequest
import dev.deepu.fast.core.net.HttpResponse
import dev.deepu.fast.core.fakehost.Reply
import dev.deepu.fast.core.runtime.CoreRig
import dev.deepu.fast.core.runtime.T3Core
import dev.deepu.fast.core.runtime.paired
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

class DelegatedPullsTest {
  private suspend fun TestScope.reviewHost(provider: String): CoreRig {
    val rig = CoreRig(this)
    rig.world.scopes += " source-control:write"
    rig.host.latencyMs = 0
    rig.start()
    rig.pair()
    rig.pass()
    val detail = detailJson.replace("github", provider).replaceFirst("{", """{"viewerPermissions":{"comment":true,"verdicts":["approve"]},""")
      .replace(""""diff":true""", """"diff":true,"comment":true,"review":{"verdicts":["approve"]}""")
    rig.host.onCall("pullRequests.list") { Reply.Success(Json.parseToJsonElement(listJson.replace("github", provider).replace("GitHub", provider))) }
    rig.host.onCall("pullRequests.detail") { Reply.Success(Json.parseToJsonElement(detail)) }
    rig.host.onCall("pullRequests.invalidate") { Reply.Success(Json.parseToJsonElement("null")) }
    rig.host.onCall("pullRequests.routing") {
      Reply.Fail(Json.parseToJsonElement("""{"_tag":"PullRequestUnavailableError","reason":"provider-unsupported"}""").jsonObject)
    }
    return rig
  }

  @Test fun unsupportedRoutingAllowsForgeWritesWithoutDroppingGitHubAccountProtection() = runTest {
    for (provider in listOf("gitlab", "bitbucket", "forgejo", "github")) {
      val rig = reviewHost(provider)
      val store = rig.core.pullRequests(backgroundScope)
      val methods = listOf("pullRequests.comment", "pullRequests.submitReview")
      methods.forEach { method -> rig.host.onCall(method) { Reply.Success(Json.parseToJsonElement("null")) } }
      store.open()
      rig.settle()
      val ref = store.state.value.rows().single().entry.ref
      store.select(ref)
      rig.settle()
      store.write(ref, PullWrite.Comment, "Thanks")
      rig.settle()
      store.write(ref, PullWrite.Review(Verdict.Approve, "old"))
      rig.settle()
      assertTrue(rig.host.requestsFor("pullRequests.submitReview").isEmpty())
      store.write(ref, PullWrite.Review(Verdict.Approve, "sha"))
      rig.settle()
      for (method in methods) {
        val sent = rig.host.requestsFor(method)
        if (provider == "github") assertTrue(sent.isEmpty())
        else {
          assertNull(sent.single().payload["expectedAccountId"])
          if (method == "pullRequests.submitReview") assertEquals("sha", sent.single().payload["expectedHeadSha"]?.jsonPrimitive?.content)
        }
      }
      store.close()
      rig.assertQuiet()
      rig.kill()
    }
  }

  @Test fun refusedPinnedHeadInServerDetailIsStaleWithoutAMessage() = runTest {
    val rig = reviewHost("github")
    rig.host.onCall("pullRequests.routing") {
      Reply.Success(Json.parseToJsonElement("""{"accountId":"account","viewer":"pat","host":"github.com"}"""))
    }
    rig.host.onCall("pullRequests.submitReview") {
      Reply.Fail(Json.parseToJsonElement("""{"_tag":"PullRequestOperationError","operation":"submitReview",
        "detail":"The head is now next, not sha. Review the new commits first."}""").jsonObject)
    }
    val store = rig.core.pullRequests(backgroundScope)
    store.open()
    rig.settle()
    val ref = store.state.value.rows().single().entry.ref
    store.select(ref)
    rig.settle()
    store.write(ref, PullWrite.Review(Verdict.Approve, "sha"))
    rig.settle()
    assertEquals(1, rig.host.requestsFor("pullRequests.submitReview").size)
    assertEquals(PullRequestProblem.Stale, store.state.value.selected?.writeError)
    store.close()
    rig.assertQuiet()
  }

  @Test fun replacedListingsCannotClearTheNewLoadAndDisposalInterruptsHiddenWork() = runTest {
    val rig = paired()
    val method = "pullRequests.list"
    val interrupted = mutableListOf<String>()
    rig.host.latencyMs = 0
    rig.host.onClientWrite = { text ->
      val frame = Json.parseToJsonElement(text)
      for (item in frame as? JsonArray ?: listOf(frame)) {
        if (item.jsonObject["_tag"]?.jsonPrimitive?.content == "Interrupt")
          interrupted += item.jsonObject.getValue("requestId").jsonPrimitive.content
      }
    }
    rig.host.onCall(method) { Reply.Silent }
    rig.host.onCall("pullRequests.invalidate") { Reply.Success(Json.parseToJsonElement("null")) }
    val store = rig.core.pullRequests(backgroundScope)
    store.open()
    rig.settle()
    store.search(PullSearch(status = PullStatus.Merged))
    rig.settle()
    store.refresh()
    rig.settle()
    store.pause()
    rig.settle()
    val ids = rig.host.requestsFor(method).map { it.id }
    assertEquals(3, ids.size)
    assertEquals(ids.take(2), interrupted.filter { it in ids })
    assertEquals(1, store.state.value.loading.size)
    assertTrue(store.state.value.problems.isEmpty())
    store.close()
    rig.settle()
    assertEquals(ids, interrupted.filter { it in ids })
    assertEquals(PullRequestsState(), store.state.value)
    rig.assertQuiet()
  }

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

  @Test fun wrappedCoreKeepsTheReadableListOnDetailDenial() = runTest {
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
    assertEquals(PullRequestProblem.Denied, store.state.value.selected?.problems?.get(PullRequestSection.Detail))
    assertEquals(ref, store.state.value.rows().single().entry.ref)
    assertTrue(store.state.value.problems.isEmpty())
    store.close()
    rig.assertQuiet()
  }
}
