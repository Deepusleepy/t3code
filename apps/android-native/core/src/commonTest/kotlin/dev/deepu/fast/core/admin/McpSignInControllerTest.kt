package dev.deepu.fast.core.admin

import dev.deepu.fast.core.*
import dev.deepu.fast.core.domain.McpSignIn
import kotlin.test.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.test.*

@OptIn(ExperimentalCoroutinesApi::class)
class McpSignInControllerTest {
  private val target = McpSignIn(ThreadId("thread"), "session", "docs")
  private val start = """{"authorizationUrl":"https://auth.example.org/start","signedInAt":null}"""
  private val done = """{"signedInAt":"2026-07-12T10:00:00Z"}"""

  private fun host(reply: suspend (String, String) -> String) =
    AdminHost(Owner(EnvironmentId("desktop"), 1), "Desktop", object : AdminConnection {
      override suspend fun call(method: String, payload: String) = reply(method, payload)
      override fun subscribe(method: String, payload: String) = emptyFlow<String>()
    }, true)

  @Test fun onlyHttpsOrExplicitLoopbackCanOpen() {
    listOf("https://login.example.org/oauth?redirect=http%3A%2F%2Fexample.org", "http://localhost:8000",
      "http://127.0.0.1:42/callback", "http://[::1]/").forEach { assertTrue(validAuthorizationUrl(it), it) }
    listOf("javascript:alert(1)", "file:///tmp", "intent://example", "http://example.org", "http://localhost.evil",
      "https://a@b", "http://localhost:9@evil", "http://127.0.0.256", "http://[::2]", "http://127.1",
      "https://a\\@b", "https:///empty", "https://bad:65536", "https://x/\n", "https://x/" + "a".repeat(16384))
      .forEach { assertFalse(validAuthorizationUrl(it)) }
  }

  @Test fun startReopenAndCompleteUseOnlyTheOriginalTarget() = runTest {
    var starts = 0
    var finishes = 0
    val controller = McpSignInController(this, host { method, payload ->
      val input = payload.fields()
      assertEquals("thread", input.text("threadId"))
      assertEquals("session", input.text("providerThreadId"))
      assertEquals("docs", input.text("server"))
      when (method) {
        "provider.mcpSignIn.start" -> { starts++; start }
        "provider.mcpSignIn.complete" -> {
          finishes++
          assertEquals("http://localhost/cb?code=test", input.text("callbackUrl"))
          done
        }
        else -> fail()
      }
    }, target)
    controller.start { false }
    runCurrent()
    assertTrue(controller.state.value.browserFailed)
    controller.start { it == "https://auth.example.org/start" }
    runCurrent()
    assertTrue(controller.state.value.waiting)
    controller.complete("javascript:bad")
    assertEquals(AdminProblem.Invalid, controller.state.value.problem)
    controller.complete(" http://localhost/cb?code=test ")
    controller.complete("http://localhost/again")
    runCurrent()
    assertEquals(1, starts)
    assertEquals(1, finishes)
    assertNotNull(controller.state.value.signedInAt)
    assertFalse(controller.state.value.toString().contains("code="))
  }

  @Test fun cancellationDiscardsLateRepliesAndStopsWork() = runTest {
    var cancelled = false
    val controller = McpSignInController(this, host { _, _ ->
      try { awaitCancellation() } finally { cancelled = true }
    }, target)
    controller.start { fail() }
    runCurrent()
    controller.cancel()
    runCurrent()
    assertTrue(cancelled)
    assertEquals(McpSignInState(), controller.state.value)
  }

  @Test fun alreadySignedInInvalidAndDeniedNeverLaunch() = runTest {
    val signed = McpSignInController(this, host { _, _ -> """{"authorizationUrl":null,"signedInAt":"2026-07-12T10:00:00Z"}""" }, target)
    val invalid = McpSignInController(this, host { _, _ -> start.replace("https:", "intent:") }, target)
    val denied = McpSignInController(this, host { _, _ -> fail() }.copy(canOperate = false), target)
    listOf(signed, invalid, denied).forEach { it.start { fail() } }
    runCurrent()
    assertNotNull(signed.state.value.signedInAt)
    assertEquals(AdminProblem.Invalid, invalid.state.value.problem)
    assertEquals(AdminProblem.Denied, denied.state.value.problem)
  }

  @Test fun unconfirmedCompletionIsNeverReplayed() = runTest {
    var count = 0
    val controller = McpSignInController(this, host { method, _ ->
      if (method.endsWith("start")) start else { count++; throw AdminFailure(AdminProblem.Unconfirmed) }
    }, target)
    controller.start { true }
    runCurrent()
    repeat(2) {
      controller.complete("http://localhost/cb?code=test")
      runCurrent()
    }
    assertEquals(1, count)
    assertEquals(AdminProblem.Unconfirmed, controller.state.value.problem)
  }
}
