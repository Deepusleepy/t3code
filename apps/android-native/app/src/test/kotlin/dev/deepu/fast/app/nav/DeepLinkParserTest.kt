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
      "new?model=org%2Fmodel&repo=org%2Fname&prompt=Fix+%26+test&provider=Codex" to
        DeepLink.NewChat("Fix & test", repo = "org/name", provider = "codex", model = "org/model"),
      "new-task?project=repo&text=Review+%F0%9F%9A%80" to DeepLink.NewChat("Review 🚀", project = project),
      "new?prompt=Test&repo=https%3A%2F%2Fgit.example.org%2Fteam%2Fapp" to
        DeepLink.NewChat("Test", repo = "https://git.example.org/team/app"),
      "threads/host/chat:1?prompt=Follow+up%0A%252B" to DeepLink.Thread(ref, prompt = "Follow up\n%2B"),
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

  @Test fun terminalLinksRequireTrimmedIdsWithinTheTerminalKeyLimit() {
    val id = "t".repeat(128)
    for (route in listOf("terminal/host/chat:1", "threads/host/chat:1/terminal")) {
      val prefix = "t3code://$route?terminalId="
      assertEquals(DeepLink.Terminal(ref, id), DeepLinkParser.parse(prefix + id))
      assertNull(DeepLinkParser.parse(prefix + id + "t"))
      assertNull(DeepLinkParser.parse(prefix + "%20shell"))
      assertNull(DeepLinkParser.parse(prefix + "shell%20"))
    }
    assertNull(DeepLinkParser.parse("t3code://terminal/host/%20chat"))
  }

  @Test fun promptsAndTargetsRejectHiddenCodePointsWithoutLoggingDrafts() {
    val thread = DeepLinkParser.parse("t3code://threads/host/chat:1?prompt=private")
    assertEquals(DeepLink.Thread(ref, prompt = "private"), thread)
    assertFalse("private" in thread.toString())
    for (hidden in listOf("%F3%A0%80%80", "%F3%A0%81%BF", "%F3%A0%84%80", "%CD%8F", "%F0%9D%85%B3", "%E2%80%8B", "%C2%85", "%01")) {
      for (route in listOf("new?prompt=a", "new?prompt=a&model=b", "threads/a/b?prompt=a", "threads/a/b", "files/a/b/c")) {
        assertNull(DeepLinkParser.parse("t3code://$route$hidden"), "$route$hidden")
      }
    }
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
      "new?prompt=a&text=b", "new?prompt=x&project=a&repo=b", "new?prompt=a&model=b&model=c",
      "new?prompt=x&provider=", "new?prompt=x&send=true", "new?model=x", "new?prompt=x&repo=../x",
      "new?prompt=x&repo=https://user@example.com/x", "new?prompt=x&repo=javascript:alert(1)",
      "threads/a/b?prompt=x&messageId=y", "threads/a/b?prompt=" + "a".repeat(8001),
      "pair?pairingUrl=javascript:alert(1)", "connections?pairingUrl=https://example.org", "pair?pairingUrl=http://x@y/%23token=a",
      "pull-requests/a/b/c/0", "pull-requests/a/b/c/+1", "pull-requests/a/b/c/2147483648", "pull-requests/a/b/c/1/x",
      "issues/a/b/c/d", "issues/a/b/c/d/e?host=user@host", "workflows/a", "workflows/a/b/c",
      "threads/a/" + "x".repeat(257), "new?prompt=" + "a".repeat(8001), "new?prompt=" + "b".repeat(33000),
      "files/a/b/" + List(20) { "a".repeat(220) }.joinToString("/"),
    )) assertNull(DeepLinkParser.parse("deepufast://$route"), route.take(80))
  }
}
