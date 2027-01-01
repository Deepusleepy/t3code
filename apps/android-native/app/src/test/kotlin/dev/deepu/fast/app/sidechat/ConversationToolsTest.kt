package dev.deepu.fast.app.sidechat

import android.graphics.Bitmap
import android.graphics.Canvas
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.text.BasicSecureTextField
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.unit.dp
import dev.deepu.fast.app.corePlatform
import dev.deepu.fast.app.coreScope
import dev.deepu.fast.app.fakeSocketThread
import dev.deepu.fast.app.pairNow
import dev.deepu.fast.app.startInFront
import dev.deepu.fast.app.theme.*
import dev.deepu.fast.app.ui.Txt
import dev.deepu.fast.core.*
import dev.deepu.fast.core.domain.Lineage
import dev.deepu.fast.core.domain.LineageKind
import dev.deepu.fast.core.domain.Visibility
import dev.deepu.fast.core.fakehost.FakeHost
import dev.deepu.fast.core.fakehost.FakeWorld
import dev.deepu.fast.core.fakehost.InMemoryVault
import dev.deepu.fast.core.runtime.T3Core
import dev.deepu.fast.core.wire.ShellStreamCodec
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import dev.deepu.fast.core.persist.OperationId
import dev.deepu.fast.core.present.*
import dev.deepu.fast.app.commands.Suggestions
import kotlinx.coroutines.CompletableDeferred
import dev.deepu.fast.core.sidechat.*
import java.io.File
import kotlin.test.*
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.shadows.ShadowDialog

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "w360dp-h640dp-xhdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class ConversationToolsTest {
  @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
  private val parent = ThreadRef(EnvironmentId("host"), ThreadId("main"))
  private val chat = SideChat(parent, ThreadId("child"), "Test strategy", running = true)
  private val run = RunId("reply")
  private val limit = RateLimit(parent.threadId, run, "2026-12-31T19:30:00Z")
  private val reply = AssistantMessage(parent, MessageId("msg"), "Keep the cache local to each host.")
  private val citation = reply.cite(0, reply.text.length)
  private val request = SecretRequest(parent.threadId, ItemId("item"), "Access token",
    "Read the build logs for this project.", SecretStatus.Pending, Visibility.Local)

  @Test fun streamingRevisionsSkipTheBarUntilItsInputsChange() {
    val scope = coreScope()
    val socket = fakeSocketThread()
    try {
      val tokens = Channel<Unit>(Channel.UNLIMITED)
      val host = FakeHost(socket)
      val world = FakeWorld(host, socket, pace = { tokens.receive() })
      val core = T3Core(corePlatform(compose.activity.filesDir, InMemoryVault(), host, host, scope, { "test" }))
      core.startInFront()
      core.pairNow(world)
      val ref = ThreadRef(EnvironmentId(world.environment), ThreadId("thread-3"))
      val handle = core.thread(ref)
      fun awaitModel(ready: (ThreadModel) -> Boolean) = runBlocking { withTimeout(15_000) { handle.model.first(ready) } }
      val initial = awaitModel { it.status == ThreadStatus.Current }
      assertNotNull(handle.send("Test streaming", initial.composer))
      fun length(model: ThreadModel) = model.rows.filterIsInstance<AssistantMessageRow>().lastOrNull { it.streaming }?.text?.length ?: 0
      fun nextToken(): ThreadModel {
        val before = length(handle.model.value)
        tokens.trySend(Unit)
        return awaitModel { length(it) > before }.also(handle::presented)
      }
      var shellReads = 0
      val observed = object : T3Core by core {
        override fun shell(environment: EnvironmentId): Nothing? {
          shellReads++
          return null
        }
      }
      var model by mutableStateOf(nextToken())
      var tool by mutableStateOf<ThreadTool?>(null)
      var displayed = 0L
      compose.setContent {
        val current = model
        SideEffect { displayed = current.revision }
        ConversationBar(observed, ref, current, null, null, tool, {}, {}, { _, _ -> })
      }
      compose.waitForIdle()
      assertEquals(1, shellReads)
      repeat(3) {
        model = nextToken()
        compose.waitForIdle()
        assertEquals(model.revision, displayed)
        assertEquals(1, shellReads)
      }
      compose.runOnIdle { tool = ThreadTool.Git }
      compose.waitForIdle()
      assertEquals(2, shellReads)
      handle.close()
    } finally {
      scope.cancel()
      socket.cancel()
    }
  }

  @Test fun onlySideChatsAndTheOpenThreadsRecoveryChangeTheBar() = runBlocking {
    val initial = ShellStreamCodec().decodeArchived(
      """{"compactShell":true,"snapshotSequence":1,"threads":[{"id":"main","projectId":"p","title":"Main","createdAt":"2026-12-01T00:00:00Z"}]}"""
    ).threads
    val main = initial["main"]!!
    val child = main.copy(id = chat.id, title = chat.title, activityLive = true,
      lineage = Lineage(main.id, main.id, LineageKind.SideChat))
    val side = initial.put("child", child)
    val unrelated = side.put("other", child.copy(id = ThreadId("other"), lineage = Lineage(null, main.id, LineageKind.Listed)))
    val streaming = unrelated.put("main", main.copy(preview = "streaming"))
    val recovering = streaming.put("main", main.copy(limitRecovery = """{"runId":"reply","resetAt":"2026-12-31T19:30:00Z"}"""))
    val damaged = recovering.put("main", main.copy(limitRecovery = "{"))
    val states = flowOf(initial, side, unrelated, streaming, recovering, damaged, damaged.remove("child"))
      .conversationState(parent, parent).toList()
    val empty = Conversation(parent)
    val withChat = Conversation(parent, listOf(chat))
    assertEquals(listOf(empty to null, withChat to null, withChat to limit, withChat to null, empty to null), states)
  }

  @Test fun secretIsPrivateEvenWhenRevealedAndNeverSurvivesASendFailure() {
    var attempts = 0
    var dismissed = false
    lateinit var borrowed: CharArray
    compose.setContent {
      FastThemeProvider {
        SecretRequestSheet(parent.environmentId, request, { _, payload ->
          borrowed = payload
          if (++attempts == 1) error("Transport failure")
        }) { dismissed = true }
      }
    }
    val field = compose.onNodeWithContentDescription("Access token")
    compose.onNodeWithText("Submit").assertIsNotEnabled()
    field.performSemanticsAction(SemanticsActions.SetText) { it(AnnotatedString("sample-private")) }
    compose.onNodeWithText("Show").performClick()
    compose.onNodeWithText("Hide").assertIsDisplayed()
    val config = field.fetchSemanticsNode().config
    assertTrue(SemanticsProperties.Password in config)
    assertTrue(config[SemanticsProperties.IsEditable])
    assertTrue(SemanticsActions.RequestFocus in config && SemanticsActions.OnImeAction in config)
    assertEquals("•".repeat("sample-private".length), config[SemanticsProperties.EditableText].text)
    assertEquals(config[SemanticsProperties.EditableText], config[SemanticsProperties.InputText])
    assertFalse(config.toString().contains("sample-private"))
    assertTrue(ShadowDialog.getLatestDialog().window!!.attributes.flags and WindowManager.LayoutParams.FLAG_SECURE != 0)
    compose.onNodeWithText("Submit").performClick()
    compose.onNodeWithText("Submit").assertIsNotEnabled()
    assertTrue(borrowed.all { it == '\u0000' })
    compose.onNodeWithText("Show").assertIsDisplayed()
    assertFalse(dismissed)
    compose.onNodeWithText("Couldn’t send the answer. Try again.")
      .assert(SemanticsMatcher.expectValue(SemanticsProperties.LiveRegion, LiveRegionMode.Polite))
    field.performSemanticsAction(SemanticsActions.SetText) { it(AnnotatedString("replacement")) }
    compose.onNodeWithText("Submit").performClick()
    compose.onNodeWithText("Submit").assertDoesNotExist()
    assertEquals(0, compose.activity.window.attributes.flags and WindowManager.LayoutParams.FLAG_SECURE)
    assertTrue(dismissed && borrowed.all { it == '\u0000' })
  }

  @Test fun identicalRequestsNeverCarryValuesToAnotherHost() {
    var environment by mutableStateOf(parent.environmentId)
    var item by mutableStateOf(request)
    var transport by mutableStateOf(SecretTransport { _, _ -> fail("First host") })
    compose.setContent {
      FastThemeProvider { SecretRequestSheet(environment, item, transport) {} }
    }
    val field = compose.onNodeWithContentDescription("Access token")
    field.performSemanticsAction(SemanticsActions.SetText) { it(AnnotatedString("private")) }
    compose.onNodeWithText("Show").performClick()
    compose.onNodeWithText("Submit").assertIsEnabled()
    compose.runOnIdle { environment = EnvironmentId("other") }
    compose.onNodeWithText("Submit").assertIsNotEnabled()
    compose.onNodeWithText("Show").assertIsDisplayed()
    field.performTextInput("other value")
    compose.onNodeWithText("Submit").assertIsEnabled()
    compose.runOnIdle { transport = SecretTransport { _, _ -> fail("Second host") } }
    compose.onNodeWithText("Submit").assertIsNotEnabled()
    compose.onNodeWithText("Show").assertIsDisplayed()
    compose.runOnIdle { item = request.copy(visibility = Visibility.Inherited) }
    compose.onNodeWithText("Submit").assertDoesNotExist()
  }

  @OptIn(ExperimentalFoundationApi::class)
  @Test fun clearingAnAlreadyEmptySecretAlsoErasesItsEditHistory() {
    val entry = TextFieldState()
    compose.setContent { BasicSecureTextField(entry) }
    val field = compose.onNode(hasSetTextAction())
    field.performTextInput("private")
    field.performTextClearance()
    compose.runOnIdle {
      assertTrue(entry.text.isEmpty() && entry.undoState.canUndo)
      entry.clearEntry()
      assertFalse(entry.undoState.canUndo || entry.undoState.canRedo)
      entry.undoState.undo()
      assertTrue(entry.text.isEmpty())
    }
  }

  @Test fun plainFieldsAreReadableAndBothKindsClearOnFailure() {
    val mixed = request.copy(fields = listOf(SecretField("user", "User", secret = false), SecretField("key", "Key")))
    compose.setContent {
      FastThemeProvider { SecretRequestSheet(parent.environmentId, mixed, { _, _ -> error("Offline") }) {} }
    }
    val user = compose.onNodeWithContentDescription("User")
    val key = compose.onNodeWithContentDescription("Key")
    user.performTextInput("account")
    val config = user.fetchSemanticsNode().config
    assertFalse(SemanticsProperties.Password in config)
    assertEquals("account", config[SemanticsProperties.EditableText].text)
    key.performTextInput("sensitive")
    compose.onNodeWithText("Submit").performClick()
    compose.onNodeWithText("Submit").assertIsNotEnabled()
    for (field in listOf(user, key)) {
      assertEquals("", field.fetchSemanticsNode().config[SemanticsProperties.EditableText].text)
    }
  }

  @Test fun dismissDoesNotDeclineOrCarryInputIntoAnotherRequest() {
    var item by mutableStateOf(request)
    var action: String? = null
    compose.setContent {
      FastThemeProvider {
        SecretRequestSheet(parent.environmentId, item, { _, payload ->
          val response = Json.parseToJsonElement(payload.concatToString()).jsonObject.getValue("answer").jsonObject
          action = response.getValue("type").jsonPrimitive.content
          assertEquals(setOf("type"), response.keys)
        }) {}
      }
    }
    compose.onNodeWithContentDescription("Access token").performSemanticsAction(SemanticsActions.SetText) { it(AnnotatedString("sample")) }
    compose.onNodeWithText("Submit").assertIsEnabled()
    compose.onNode(SemanticsMatcher.keyIsDefined(SemanticsActions.Dismiss)).performSemanticsAction(SemanticsActions.Dismiss)
    compose.onNodeWithText("Submit").assertDoesNotExist()
    assertNull(action)
    compose.runOnIdle { item = request.copy(itemId = ItemId("other")) }
    compose.onNodeWithText("Submit").assertIsNotEnabled()
    compose.onNodeWithText("Decline").performClick()
    assertEquals("decline", action)
  }

  @Test fun failedForkKeepsTheQuestionAndRetriesTheSameRequestAcrossReconnect() {
    val sent = mutableListOf<ThreadFork>()
    var available by mutableStateOf(true)
    var dismissed by mutableStateOf(false)
    var started: Pair<ThreadRef, String>? = null
    compose.setContent {
      FastThemeProvider {
        if (!dismissed) ForkSheet(parent, "Main", true, available, { dismissed = true },
          { sent.add(it); sent.size == 2 }, { fail() }, { ref, question -> started = ref to question })
      }
    }
    compose.onNodeWithContentDescription("Side question").assertIsFocused().performTextInput("Why?")
    compose.onNodeWithContentDescription("Start side chat").performClick()
    compose.onNodeWithText("Couldn’t confirm the fork. Try again.").assertExists()
    assertNull(started)
    compose.runOnIdle { available = false }
    compose.onNodeWithContentDescription("Start side chat").assertIsNotEnabled()
    compose.onNodeWithContentDescription("Side question").assertTextEquals("Why?")
    compose.runOnIdle { available = true }
    compose.onNodeWithContentDescription("Start side chat").performClick()
    compose.waitForIdle()
    assertSame(sent.first(), sent.last())
    assertEquals(ThreadRef(parent.environmentId, sent.first().target) to "Why?", started)
    assertTrue(dismissed)
  }

  @Test fun initialQuestionIsConsumedOnlyAfterRetryEnqueuesIt() {
    var attempts = 0
    var consumed = 0
    compose.setContent {
      FastThemeProvider {
        InitialMessage("Why?", { consumed++ }) { if (++attempts == 1) null else OperationId("sent") }
      }
    }
    compose.onNodeWithText("Why?").assertExists()
    assertEquals(0, consumed)
    compose.onNodeWithText("Couldn’t send. Retry").performClick()
    compose.waitForIdle()
    assertEquals(2, attempts)
    assertEquals(1, consumed)
  }

  @Test fun onlyConnectedReadyMainThreadsOfferSideCommands() {
    val ready = ThreadHeader("Main", null, null, null, workspace = ThreadWorkspace.Checkout, sideChatReady = true)
    assertTrue(ready.canStartSideChat(true, true))
    assertFalse(ready.canStartSideChat(false, true))
    assertFalse(ready.canStartSideChat(true, false))
    assertFalse(ready.copy(sideChatReady = false).canStartSideChat(true, true))
    for (workspace in listOf(ThreadWorkspace.WorktreeMissing, ThreadWorkspace.WorktreeComing)) {
      assertFalse(ready.copy(workspace = workspace).canStartSideChat(true, true))
    }
    for (kind in ChildKind.entries) {
      val family = ThreadFamily(ParentLink(parent, "Main", kind), emptyList())
      assertFalse(ready.copy(family = family).canStartSideChat(true, true))
    }
    var connected by mutableStateOf(false)
    val field = TextFieldState("/")
    compose.setContent {
      FastThemeProvider {
        val side: (() -> Unit)? = if (ready.canStartSideChat(connected, true)) ({}) else null
        Column {
          SideChatsRow(Conversation(parent, listOf(chat)), side, {})
          Suggestions(field, { null }, {}, side)
        }
      }
    }
    compose.onNodeWithText(chat.title).assertExists()
    for (label in listOf("Side chat", "/side", "/btw")) compose.onNodeWithText(label).assertDoesNotExist()
    compose.runOnIdle { connected = true }
    for (label in listOf("Side chat", "/side", "/btw")) compose.onNodeWithText(label).assertExists()
  }

  @Test fun declineWaitsForTransportAndAllowsRetryAfterFailure() {
    val result = CompletableDeferred<Boolean>()
    var attempts = 0
    var dismissed = false
    val transport = SecretTransport { _, _ -> if (++attempts == 1) check(result.await()) }
    compose.setContent {
      FastThemeProvider { SecretRequestSheet(parent.environmentId, request, transport) { dismissed = true } }
    }
    compose.onNodeWithText("Decline").performClick()
    compose.onNodeWithText("Decline").assertIsNotEnabled()
    assertFalse(dismissed)
    compose.runOnIdle { result.complete(false) }
    compose.onNodeWithText("Couldn’t send the answer. Try again.").assertExists()
    compose.onNodeWithText("Decline").performClick()
    compose.waitForIdle()
    assertTrue(dismissed)
  }

  @Test fun launchQuestionAndForkFromTheChosenReply() {
    var question by mutableStateOf<String?>(null)
    var chosen: ForkPoint? = null
    compose.setContent {
      FastThemeProvider {
        if (question == null) SideChatSheet({}, { question = it })
        else ForkThreadSheet(ForkPoint.Reply(run), reply.text, {}) { chosen = it }
      }
    }
    compose.onNodeWithContentDescription("Start side chat").assertIsNotEnabled()
    compose.onNodeWithContentDescription("Side question").assertIsFocused().performTextInput("Why?")
    compose.onNodeWithContentDescription("Start side chat").performClick()
    compose.onNode(hasText("Fork thread") and hasClickAction()).assertHeightIsAtLeast(48.dp).performClick()
    assertEquals("Why?", question)
    assertEquals(ForkPoint.Reply(run), chosen)
  }

  @Test fun chooseSideChatReturnToMainJumpAndToggleRecovery() {
    var state by mutableStateOf(Conversation(parent, listOf(chat)))
    var recovery by mutableStateOf(limit)
    var time by mutableLongStateOf(limit.resetMs - 1)
    var jump: CitationJump? = null
    compose.setContent {
      FastThemeProvider {
        Column {
          SideChatsRow(state, {}, { state = state.select(it) })
          CitationPill(citation, { jump = it.resolve(listOf(reply)) })
          RateLimitBanner(recovery, time, { recovery = it.copy(autoResume = !it.autoResume) })
        }
      }
    }
    compose.onNodeWithText("Side chat").assertWidthIsAtLeast(80.dp)
    compose.onNodeWithText(chat.title).assertHeightIsAtLeast(48.dp).performClick()
    assertEquals(chat.id, state.open)
    compose.onNodeWithText("Main chat").assertWidthIsAtLeast(80.dp).performClick()
    assertNull(state.open)
    compose.onNodeWithContentDescription("Jump to quoted reply: ${citation.text}").assertHeightIsAtLeast(48.dp).performClick()
    assertEquals(CitationJump(0, reply.text.indices), jump)
    compose.onNodeWithText("Resume at reset").performClick()
    compose.onNodeWithText("Cancel auto-resume").performClick()
    compose.runOnIdle { time++ }
    compose.onNodeWithText("Resume now").performClick()
    assertTrue(recovery.autoResume)
  }

  @Test fun citationPreviewIsBoundedForBothTextAndComment() {
    val long = "x".repeat(118) + "🔑" + "y".repeat(7880)
    var quote by mutableStateOf(citation.copy(text = long))
    compose.setContent { FastThemeProvider { CitationPill(quote, {}) } }
    val preview = "x".repeat(118) + "…"
    compose.onNodeWithContentDescription("Jump to quoted reply: $preview").assertTextEquals("“$preview”")
    compose.runOnIdle { quote = quote.copy(comment = "Note\n" + long.take(200)) }
    val note = "Note " + "x".repeat(114) + "…"
    compose.onNodeWithContentDescription("Jump to quoted reply: $note").assertTextEquals("“$note”")
  }

  @Test fun contrastAndLayoutsInBothThemes() {
    fun checkContrast(a: Color, b: Color) {
      val x = a.luminance()
      val y = b.luminance()
      assertTrue((maxOf(x, y) + 0.05f) / (minOf(x, y) + 0.05f) >= 4.5f)
    }
    var dark by mutableStateOf(false)
    var sheet by mutableStateOf("tools")
    compose.setContent {
      FastThemeProvider(dark = dark) {
        Column(Modifier.fillMaxSize().background(Fast.colors.screen).padding(16.dp),
          verticalArrangement = Arrangement.spacedBy(16.dp)) {
          Txt("Build review", Fast.type.titleBold, Fast.colors.foreground)
          SideChatsRow(Conversation(parent, listOf(chat)), {}, {})
          CitationPill(citation, {})
          RateLimitBanner(limit, 0L, {})
        }
        when (sheet) {
          "secret" -> SecretRequestSheet(parent.environmentId, request, { _, _ -> }) {}
          "side" -> SideChatSheet({}, {})
          "fork" -> ForkThreadSheet(ForkPoint.Reply(run), reply.text, {}) {}
        }
      }
    }
    for (theme in listOf(LightTheme, DarkTheme)) {
      val colors = theme.colors
      checkContrast(colors.foreground, colors.card)
      checkContrast(colors.foregroundMuted, colors.groupedCard)
      checkContrast(colors.foregroundMuted, colors.secondary)
      checkContrast(colors.primaryText, colors.secondary)
      checkContrast(colors.primaryForeground, colors.primary)
      for (name in listOf("tools", "secret", "side", "fork")) {
        compose.runOnIdle {
          dark = colors.isDark
          sheet = name
        }
        compose.waitForIdle()
        val label = when (name) {
          "secret" -> "Submit"
          "side" -> "Start side chat"
          "fork" -> "Fork thread"
          else -> "Resume at reset"
        }
        compose.onNode((if (name == "side") hasContentDescription(label) else hasText(label)) and hasClickAction()).assertIsDisplayed().assertHeightIsAtLeast(48.dp)
        if (name == "secret") {
          compose.onNodeWithContentDescription("Access token").performSemanticsAction(SemanticsActions.SetText) {
            it(AnnotatedString("example"))
          }
          compose.onNodeWithText("Submit").assertIsEnabled()
        }
        val directory = System.getenv("SIDECHAT_RENDERS") ?: continue
        compose.runOnIdle {
          val view = compose.activity.window.decorView
          val image = Bitmap.createBitmap(view.width, view.height, Bitmap.Config.ARGB_8888)
          val canvas = Canvas(image)
          view.draw(canvas)
          if (name != "tools") ShadowDialog.getLatestDialog().window!!.decorView.draw(canvas)
          val mode = if (dark) "dark" else "light"
          File(directory, "$name-$mode.png").outputStream().use { image.compress(Bitmap.CompressFormat.PNG, 100, it) }
          image.recycle()
        }
      }
    }
  }
}
