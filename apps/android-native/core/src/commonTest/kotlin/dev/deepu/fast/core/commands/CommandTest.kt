package dev.deepu.fast.core.commands

import dev.deepu.fast.core.wire.JsonReader
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.test.runTest

class CommandTest {
  private fun trigger(text: String, cursor: Int = text.length) = requireNotNull(Trigger.at(text, cursor))

  @Test fun scriptPunctuationSeparatesMentionsWithoutLosingText() {
    val text = "@src，@other"
    val edit = trigger(text, 4).select(text, Suggestion(Kind.File, "src/Main.kt"))
    assertEquals("[Main.kt](src/Main.kt)，@other", edit.text)
    assertEquals("other", trigger(text).query)
    assertEquals("review", trigger("请用，\$review").query)
    assertEquals("src", trigger("请看，@src").query)
    assertEquals("src", trigger("انظر،@src").query)
    assertEquals("docs/说明，草稿", trigger("@docs/说明，草稿").query)
  }

  @Test fun completingBeforeASeparatorClosesSuggestions() {
    for (separator in listOf('\n', '\t', ',', '，')) {
      val text = "\$rev${separator}next"
      val edit = trigger(text, 4).select(text, Suggestion(Kind.Skill, "review"))
      assertEquals("\$review${separator}next", edit.text)
      assertNull(Trigger.at(edit.text, edit.cursor), edit.text)
    }
  }

  @Test fun refreshIncludesMachineCatalogForProvidersWithoutWorkspaceDiscovery() {
    val rpc = catalogRpc("acp", "here")
    assertFalse("\"workspaceSnapshotsOnDemand\":true" in rpc.encode(Unit))
    val reply = """{"providers":[{"instanceId":"acp","driver":"acpRegistry","slashCommands":[{"name":"init"}],
      "skills":[{"name":"review","enabled":true}],"workspaceSnapshots":[]}]}"""
    val catalog = rpc.read(JsonReader(reply))
    assertEquals(listOf("/init", "review"), catalog.match(trigger("/"), emptySet()).map { it.title })
  }

  @Test fun relativeAndWindowsQueriesKeepNormalizedFileResults() {
    val reply = """{"entries":[{"kind":"file","path":"src/Main.kt"}]}"""
    for (query in listOf("./src", ".\\src\\Ma", "src\\Ma")) {
      assertEquals(listOf("src/Main.kt"), entriesRpc(query).read(JsonReader(reply)).map { it.name }, query)
    }
  }

  @Test fun onlyActiveTokensOutsideCode() {
    for (text in listOf("a@b.co", "https://example.org/@foo", "//server", "/src/main", "`look @file", "```kt\n/cmd", "  ~~~\n@file", "\$20", "@file:17")) {
      assertNull(Trigger.at(text, text.length), text)
    }
    assertNull(Trigger.at("/src/main", 3))
    assertEquals("review", trigger("```\n@skip\n```\n/review").query)
    assertEquals("skill", trigger("use \$skill").query)
  }

  @Test fun editReplacesWholeTokenWithoutEatingPunctuationOrFollowingText() {
    val text = "📁 see @old, then go"
    val active = trigger(text, text.indexOf("ld"))
    assertEquals(Trigger('@', "o", 7, 11, false), active)
    val link = "[a\\_b&#91;1&#93;.kt](src/a_b%5B1%5D.kt)"
    assertEquals(ComposerEdit("📁 see $link, then go", 7 + link.length, null), active.select(text, Suggestion(Kind.File, "src/a_b[1].kt")))
    assertEquals("[index.ts](C:%5Crepo%5Cindex.ts)", fileLink("C:\\repo\\index.ts"))
    assertEquals("[src](./src)", fileLink("src"))
    assertEquals("[a (1)#.md](docs/a%20%281%29%23.md)", fileLink("docs/a (1)#.md"))
    assertEquals(ComposerEdit("\$review next", 8, null), trigger("/rev next", 4).select("/rev next", Suggestion(Kind.Skill, "review")))
  }

  @Test fun onlyInvocableSkillsFromSelectedProviderAndCheckoutCompeteWithCommands() {
    val reply = """{"providers":[{"instanceId":"other","skills":[{"name":"wrong","enabled":true}]},
      {"skills":[{"name":"global","enabled":true}],"workspaceSnapshots":[
        {"cwd":"elsewhere","skills":[{"name":"leak","enabled":true}]},
        {"skills":[{"enabled":true,"name":"code-review","shortDescription":"Verify edits"},
          {"enabled":true,"name":"CODE-REVIEW"},{"enabled":false,"name":"off"},
          {"enabled":true,"name":"private","userInvocable":false}],
          "slashCommands":[{"name":"code-review"},{"name":"compact"}],"cwd":"here"}],
        "instanceId":"p","driver":"claudeAgent"}]}"""
    val rpc = catalogRpc("p", "here")
    val catalog = rpc.read(JsonReader(reply))
    val actions = setOf(BuiltIn.Model, BuiltIn.Clear)
    assertEquals(listOf("/model", "/clear", "/compact", "code-review"), catalog.match(trigger("/"), actions).map { it.title })
    assertEquals("Verify edits", catalog.match(trigger("try /crv"), actions).single().description)
    val native = rpc.read(JsonReader(reply.replace("claudeAgent", "antigravity")))
    assertEquals(Kind.Command, native.match(trigger("/code"), actions).single().kind)
    assertEquals(Kind.Skill, native.match(trigger("\$code"), actions).single().kind)
    val model = catalog.match(trigger("/mo"), actions).single()
    assertEquals(ComposerEdit("", 0, BuiltIn.Model), trigger("/mo").select("/mo", model))
  }

  @Test fun exactAndPrefixMatchesDisplaceFuzzyRowsEvenAtTheLimit() {
    val files = (0..40).joinToString(",") { """{"kind":"file","path":"src/model$it.kt"}""" }
    val json = """{"entries":[$files,{"path":"mdLib.kt","kind":"file"},{"path":"mdl","kind":"directory"},
      {"kind":"file","path":"mdLib.kt"}],"extra":{"new":true},"truncated":true}"""
    val reader = JsonReader(json)
    val result = entriesRpc("mdl").read(reader)
    reader.expectEnd()
    assertEquals(20, result.size)
    assertEquals(Kind.Folder, result.first().kind)
    assertEquals(listOf("mdl", "mdLib.kt", "model0.kt"), result.take(3).map { it.title })
  }

  @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
  @Test fun debounceCancelsObsoleteWorkBeforeAndDuringTheRequest() = runTest {
    val started = CompletableDeferred<String>()
    val stopped = CompletableDeferred<Unit>()
    val source = object : CommandSource {
      override fun current() = true
      override suspend fun catalog() = CommandCatalog.Empty
      override suspend fun entries(query: String): List<Suggestion> {
        started.complete(query)
        try {
          awaitCancellation()
        } finally {
          stopped.complete(Unit)
        }
      }
    }
    val first = async { MentionMatcher.search(source, "a") }
    testScheduler.runCurrent()
    first.cancelAndJoin()
    val next = async { MentionMatcher.search(source, "a".repeat(255) + "📁") }
    assertEquals("a".repeat(255), started.await())
    assertEquals(200L, testScheduler.currentTime)
    next.cancelAndJoin()
    assertTrue(stopped.isCompleted)
  }
}
