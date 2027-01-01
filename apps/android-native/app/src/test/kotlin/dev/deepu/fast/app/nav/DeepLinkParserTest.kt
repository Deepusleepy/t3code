package dev.deepu.fast.app.nav

import dev.deepu.fast.core.EnvironmentId
import dev.deepu.fast.core.ItemId
import dev.deepu.fast.core.MessageId
import dev.deepu.fast.core.ProjectId
import dev.deepu.fast.core.ThreadId
import dev.deepu.fast.core.ThreadRef
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import org.junit.Test

class DeepLinkParserTest {
  private val env = EnvironmentId("host")
  private val ref = ThreadRef(env, ThreadId("chat:1"))
  private val project = ProjectId("repo")

  @Test fun bothSchemesPreserveTypedTargetsAndDecodeOnce() {
    val routes = mapOf(
      "new-task" to DeepLink.NewChat(),
      "new?prompt=Fix+%2B%25%0Athen+test" to DeepLink.NewChat("Fix +%\nthen test"),
      "threads/host/chat%3A1" to DeepLink.Thread(ref),
      "threads/host/chat:1?messageId=a%2Bb" to DeepLink.Thread(ref, ThreadAnchor.Message(MessageId("a+b"))),
      "threads/host/chat:1/items/item-2" to DeepLink.Thread(ref, ThreadAnchor.Item(ItemId("item-2"))),
      "threads/host/chat:1?itemId=item-2" to DeepLink.Thread(ref, ThreadAnchor.Item(ItemId("item-2"))),
      "pull-requests/host/repo/org%2Fname/42?host=github.com" to DeepLink.PullRequest(env, project, "org/name", 42, "github.com"),
      "issues/host/repo/linear/team/ABC-123" to DeepLink.Issue(env, project, "linear", "team", "ABC-123", null),
      "workflows" to DeepLink.Workflows,
      "workflows/host/run-1" to DeepLink.WorkflowRun(env, "run-1"),
      "threads/host/chat:1/terminal?terminalId=shell" to DeepLink.Terminal(ref, "shell"),
      "terminal/host/chat:1" to DeepLink.Terminal(ref, null),
      "threads/host/chat:1/files" to DeepLink.Files(ref, null),
      "files/host/chat:1/src/a+b%20c.kt" to DeepLink.Files(ref, "src/a+b c.kt"),
      "threads/host/chat:1/files/src/a.kt" to DeepLink.Files(ref, "src/a.kt"),
    )
    for (scheme in listOf("t3code", "deepufast")) {
      for ((path, expected) in routes) assertEquals(expected, DeepLinkParser.parse("$scheme://$path"), path)
      for (route in listOf("pair", "connections/new")) {
        val link = DeepLinkParser.parse("$scheme://$route?pairingUrl=https%3A%2F%2Fexample.org%2Fpair%23token%3Dprivate")
        assertEquals(DeepLink.Pairing("https://example.org/pair#token=private"), link)
        assertFalse("private" in link.toString())
      }
    }
    assertFalse("private" in DeepLinkParser.parse("t3code://new?prompt=private").toString())
  }

  @Test fun malformedAmbiguousAndUnsafeTargetsFailClosed() {
    assertNull(DeepLinkParser.parse(null))
    for (raw in listOf("https://threads/a/b", "t3code:threads/a/b", "t3code:///threads/a/b", "deepufast://user@threads/a/b",
      "t3code://threads:42/a/b", " t3code://new", "t3code://new#prompt=hi")) assertNull(DeepLinkParser.parse(raw), raw)
    for (route in listOf(
      "unknown", "threads", "threads/a", "threads//b", "threads/a/b/", "threads/a/b/unknown",
      "threads/a/%00", "threads/a/%C0%AF", "threads/a/%", "threads/a/..", "threads/a/b?messageId=x&itemId=y",
      "threads/a/b?messageId=", "threads/a/b/messages", "threads/a/b?unknown=x", "threads/a/b/terminal/extra",
      "threads/a/b/files/../key", "files/a/b/%2Fetc", "files/a/b/%2e%2e/key", "files/a/b/%252e%252e",
      "files/a/b/a%5Cb", "files/a/b/C:/boot", "files/a/b/a//b", "terminal/a/b?command=run",
      "new?prompt=%E2%80%AEabc", "new?prompt=a&prompt=b", "new?prompt=%00", "new?text=", "new?send=true",
      "pair?pairingUrl=javascript:alert(1)", "connections?pairingUrl=https://example.org", "pair?pairingUrl=http://x@y/%23token=a",
      "pull-requests/a/b/c/0", "pull-requests/a/b/c/+1", "pull-requests/a/b/c/2147483648", "pull-requests/a/b/c/1/x",
      "issues/a/b/c/d", "issues/a/b/c/d/e?host=user@host", "workflows/a", "workflows/a/b/c",
      "threads/a/" + "x".repeat(257), "new?prompt=" + "a".repeat(8001), "new?prompt=" + "b".repeat(33000),
      "files/a/b/" + List(20) { "a".repeat(220) }.joinToString("/"),
    )) assertNull(DeepLinkParser.parse("deepufast://$route"), route.take(80))
  }
}
