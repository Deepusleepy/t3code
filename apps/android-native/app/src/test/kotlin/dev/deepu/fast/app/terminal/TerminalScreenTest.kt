package dev.deepu.fast.app.terminal

import android.content.ClipData
import android.content.ClipboardManager
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.compositeOver
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isSelected
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.pressKey
import androidx.compose.ui.test.swipeDown
import androidx.compose.ui.test.swipeUp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.deepu.fast.app.AppRig
import dev.deepu.fast.app.nav.Route
import dev.deepu.fast.core.ThreadId
import dev.deepu.fast.core.files.Workspace
import dev.deepu.fast.app.theme.FastThemeProvider
import dev.deepu.fast.app.theme.LightTheme
import dev.deepu.fast.core.fakehost.HostStream
import dev.deepu.fast.core.fakehost.Reply
import dev.deepu.fast.core.net.string
import dev.deepu.fast.core.terminal.AnsiParser
import dev.deepu.fast.core.terminal.TerminalFrame
import dev.deepu.fast.core.terminal.TerminalGrid
import java.io.File
import java.util.concurrent.CopyOnWriteArrayList
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.RuleChain
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "w360dp-h800dp-xhdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class TerminalScreenTest {
  private val compose = createAndroidComposeRule<ComponentActivity>()
  private val rig = AppRig(compose)
  @get:Rule val rules: RuleChain = RuleChain.outerRule(compose).around(rig)
  private val streams = CopyOnWriteArrayList<HostStream>()
  private val visible = mutableStateOf(true)
  private val inset = mutableStateOf(0.dp)
  private val dark = mutableStateOf(false)
  private val side = mutableStateOf(0.dp)
  private val permission = mutableStateOf(true)
  private val viewport get() = compose.onNodeWithTag("terminal-viewport", useUnmergedTree = true)

  @Test fun restoredTerminalLoadsOlderThreadWithoutOpeningChat() {
    rig.world.scopes += " terminal:read terminal:operate"
    rig.host.onStream("subscribeTerminalMetadata") {}
    rig.host.onStream("terminal.attach") { streams.add(it) }
    rig.world.elsewhere("thread-2", "thread.settle")
    rig.world.olderBefore = "2026-12-15T00:00:00.000Z"
    val env = rig.pair().environmentId
    val workspace = Workspace(env, ThreadId("thread-2"), "/work/project-site")
    val route = Route.Terminal("restored", workspace)
    assertEquals(null, rig.core.shell(env)?.value?.state?.threads?.get("thread-2"))
    compose.setContent {
      FastThemeProvider { if (visible.value) TerminalDestination(rig.core, route) { visible.value = false } }
    }
    rig.waitFor { streams.isNotEmpty() }
    assertEquals("thread-2", streams.single().request.payload.string("threadId"))
    compose.onNodeWithContentDescription("Back").performClick()
    compose.waitForIdle()
    rig.waitFor { streams.none { it.open } }
  }

  private fun show(
    history: String = "",
    writable: Boolean = true,
    states: List<String> = listOf("running"),
    sharedRows: Int? = null,
    defaultMissing: Boolean = false,
    waitForStream: Boolean = true,
    destination: Boolean = false,
  ) {
    if (destination) rig.world.scopes += " terminal:read terminal:operate"
    permission.value = writable
    val ref = rig.pair()
    val thread = ref.threadId.value
    fun summary(id: String, state: String) = """
      "threadId":"$thread","terminalId":"$id","cwd":"/workspace","worktreePath":null,
      "status":"$state","exitCode":null,"exitSignal":null,
      "label":"${if (id == "term-1") "zsh" else "bash"}","updatedAt":"now","pid":42,"hasRunningSubprocess":false
    """
    rig.host.onStream("subscribeTerminalMetadata") {
      val first = if (defaultMissing) "" else "{" + summary("term-1", "running") + "},"
      val second = summary("term-2", "running")
      it.emit(Json.parseToJsonElement("""{"type":"snapshot","terminals":[$first{$second}]}"""))
    }
    for (tag in listOf("terminal.attach", "terminal.observe")) {
      rig.host.onStream(tag) { stream ->
        val state = states.getOrElse(streams.size) { "running" }
        streams += stream
        if (state != "hold") {
          val fields = summary(checkNotNull(stream.request.payload.string("terminalId")), state)
          val cols = if (sharedRows != null) 40 else stream.request.payload["cols"] ?: 120
          val rows = sharedRows ?: stream.request.payload["rows"] ?: 30
          val data = JsonPrimitive(history)
          stream.emit(Json.parseToJsonElement("""{"type":"snapshot","snapshot":{$fields,"cols":$cols,"rows":$rows,"history":$data}}"""))
        }
      }
    }
    for (action in listOf("write", "resize", "clear", "close")) {
      rig.host.onCall("terminal.$action") { Reply.Success(JsonNull) }
    }
    compose.setContent {
      FastThemeProvider(dark.value) {
        if (destination) {
          val workspace = Workspace(ref.environmentId, ref.threadId, "/work/project-app")
          TerminalDestination(rig.core, Route.Terminal("retry", workspace)) {}
        } else if (visible.value) TerminalScreen(rig.core, ref, "/workspace", permission.value, { visible.value = false }, Modifier.padding(horizontal = side.value).padding(bottom = inset.value))
      }
    }
    compose.waitForIdle()
    if (!waitForStream) return
    rig.waitFor { streams.isNotEmpty() }
    if (states.first() == "running") rig.waitFor("Connected")
  }

  private fun writes() = rig.host.requestsFor("terminal.write").map { it.payload.string("data") }

  @OptIn(androidx.compose.ui.test.ExperimentalTestApi::class)
  @Test fun keysAndImeReachTheShellInOrderAndPasteUsesTheNegotiatedMode() {
    show("\u001b[?2004h")
    val input = compose.onNodeWithTag("terminal-input")
    compose.onNodeWithText("Esc").performClick()
    compose.onNodeWithText("Tab").performClick()
    for (ch in "cdlz") {
      compose.onNodeWithText("Ctrl").performClick().assertIsSelected()
      input.performTextInput(ch.toString())
    }
    input.performTextInput("c")
    input.performKeyInput { pressKey(Key.Enter); pressKey(Key.Backspace) }
    for (key in listOf("↑", "↓", "←", "→", "|", "/", "~")) compose.onNodeWithText(key).performScrollTo().performClick()
    compose.runOnIdle {
      compose.activity.getSystemService(ClipboardManager::class.java)!!.setPrimaryClip(ClipData.newPlainText("text", "one\n\u001btwo"))
    }
    compose.onNodeWithText("Paste").performScrollTo().performClick()
    val expected = listOf("\u001b", "\t", "\u0003", "\u0004", "\u000c", "\u001a", "c", "\r", "\u007f",
      "\u001b[A", "\u001b[B", "\u001b[D", "\u001b[C", "|", "/", "~", "\u001b[200~one\r two\u001b[201~")
    rig.waitFor { writes().lastOrNull()?.endsWith("\u001b[201~") == true }
    assertEquals(expected.joinToString(""), writes().joinToString(""))
  }

  @Test fun plainPasteAndResizeFollowMeasuredViewportWithoutReattaching() {
    show()
    fun checkSize(count: Int) {
      compose.waitForIdle()
      compose.mainClock.advanceTimeBy(250)
      rig.waitFor { rig.host.requestsFor("terminal.resize").size >= count }
      val bounds = viewport.fetchSemanticsNode().size
      val paint = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG or android.graphics.Paint.SUBPIXEL_TEXT_FLAG).apply {
        typeface = android.graphics.Typeface.MONOSPACE
        textSize = with(compose.density) { 13.sp.toPx() }
      }
      val height = kotlin.math.ceil(maxOf(paint.textSize * 1.32f, paint.descent() - paint.ascent()))
      val request = if (count == 0) streams.single().request.payload else rig.host.requestsFor("terminal.resize").last().payload
      assertEquals((bounds.width / paint.measureText("M")).toInt(), request["cols"].toString().toInt())
      assertEquals((bounds.height / height).toInt(), request["rows"].toString().toInt())
    }
    checkSize(0)
    compose.runOnIdle { inset.value = 250.dp }
    checkSize(1)
    compose.runOnIdle { inset.value = 250.1.dp }
    compose.waitForIdle()
    compose.mainClock.advanceTimeBy(250)
    compose.onNodeWithTag("terminal-input").performTextInput("hello\nworld")
    rig.waitFor { writes().isNotEmpty() }
    assertEquals(listOf("hello\rworld"), writes())
    assertEquals(1, streams.size)
    assertEquals(1, rig.host.requestsFor("terminal.resize").size)
  }

  @Config(qualifiers = "w360dp-h835dp-xhdpi")
  @Test fun keyboardDismissalRestoresFullHeightBeforeShrinkReply() {
    show()
    fun resizes() = rig.host.requestsFor("terminal.resize")
    assertEquals("40", streams.single().request.payload["rows"].toString())
    rig.host.faults.delay(30_000) { it.tag == "Exit" && it.requestId == resizes().firstOrNull()?.id }
    compose.runOnIdle { inset.value = 350.dp }
    compose.waitForIdle()
    compose.mainClock.advanceTimeBy(250)
    rig.waitFor { resizes().isNotEmpty() }
    assertEquals("20", resizes().single().payload["rows"].toString())
    compose.runOnIdle { inset.value = 0.dp }
    compose.waitForIdle()
    compose.mainClock.advanceTimeBy(250)
    rig.waitFor { resizes().size == 2 }
    assertEquals(listOf("20", "40"), resizes().map { it.payload["rows"].toString() })
    assertEquals(1, streams.size)
  }

  private fun hasRedMarker(): Boolean {
    val bounds = viewport.fetchSemanticsNode().boundsInWindow
    return compose.runOnIdle {
      val view = compose.activity.window.decorView
      val bitmap = Bitmap.createBitmap(view.width, view.height, Bitmap.Config.ARGB_8888)
      view.draw(Canvas(bitmap))
      (bounds.top.toInt() until bounds.bottom.toInt()).any { y ->
        (bounds.left.toInt() until bounds.right.toInt() step 4).any { x -> bitmap.getPixel(x, y) == Color.RED }
      }
    }
  }

  @Test fun firstAttachWrapsAnEightyColumnDiagnosticBeforeRenderingTheSuffix() {
    side.value = 10.dp
    show("a".repeat(76) + "\u001b[48;5;196mTAIL")
    compose.mainClock.advanceTimeBy(250)
    assertTrue("Diagnostic suffix is clipped", hasRedMarker())
    assertEquals("40", streams.single().request.payload["cols"].toString())
    assertTrue(rig.host.requestsFor("terminal.resize").isEmpty())
  }

  @Test fun permissionChangesKeepTheChosenShellWhenTheDefaultIsMissing() {
    show(defaultMissing = true, states = listOf("error", "running"))
    rig.waitFor("Error")
    compose.onNodeWithContentDescription("Switch terminal").performClick()
    compose.onNodeWithText("bash").performClick()
    compose.waitForIdle()
    rig.waitFor("Connected")
    for (grant in listOf(false, true)) {
      val old = streams.last()
      compose.runOnIdle { permission.value = grant }
      compose.waitForIdle()
      rig.waitFor { streams.last() !== old && !old.open }
      rig.waitFor("Connected")
      val request = streams.last().request
      assertEquals(if (grant) "terminal.attach" else "terminal.observe", request.tag)
      assertEquals("term-2", request.payload.string("terminalId"))
      assertFalse("cwd" in request.payload || "restartIfNotRunning" in request.payload)
      assertEquals(grant, "cols" in request.payload)
    }
    compose.onNodeWithTag("terminal-input").performTextInput("c")
    rig.waitFor { writes().isNotEmpty() }
    assertEquals("term-2", rig.host.requestsFor("terminal.write").single().payload.string("terminalId"))
  }

  private fun checkOversizedGrid(observer: Boolean, full: Boolean) {
    inset.value = 360.dp
    val rows = if (full) 59 else 1
    val marker = "\u001b[48;5;196mprompt\u001b[0m"
    val state = if (observer) "running" else "exited"
    show("line\r\n".repeat(rows) + marker + if (observer) "" else "\u001b[H", !observer, listOf(state), sharedRows = 60)
    rig.waitFor(if (observer) "Connected" else "Exited")
    assertTrue("Live output should be visible", hasRedMarker())
    viewport.performTouchInput { if (full) swipeDown() else swipeUp() }
    compose.waitForIdle()
    compose.onNodeWithText(TerminalWords.Jump).performClick()
    compose.waitForIdle()
    assertTrue("Jump should restore live output", hasRedMarker())
    assertTrue(rig.host.requestsFor("terminal.resize").isEmpty())
    if (observer) assertFalse("cols" in streams.single().request.payload)
  }

  @Test fun observerSeesShortOutput() = checkOversizedGrid(observer = true, full = false)
  @Test fun observerSeesLastRow() = checkOversizedGrid(observer = true, full = true)
  @Test fun exitedShellShowsShortOutput() = checkOversizedGrid(observer = false, full = false)
  @Test fun exitedShellShowsLastRow() = checkOversizedGrid(observer = false, full = true)

  @Test fun collapsedViewportCannotAttachOrResizeTheHost() {
    inset.value = 800.dp
    show(waitForStream = false)
    compose.mainClock.advanceTimeBy(250)
    assertTrue(streams.isEmpty())
    compose.runOnIdle {
      side.value = 180.dp
      inset.value = 0.dp
    }
    compose.waitForIdle()
    compose.mainClock.advanceTimeBy(250)
    assertTrue(streams.isEmpty())
    compose.runOnIdle { side.value = 0.dp }
    rig.waitFor("Connected")
    compose.runOnIdle { inset.value = 800.dp }
    compose.waitForIdle()
    compose.mainClock.advanceTimeBy(250)
    assertEquals(1, streams.size)
    assertTrue(rig.host.requestsFor("terminal.resize").isEmpty())
  }

  @Test fun destinationKeepsTheSecondShellReadOnlyUntilItsSnapshotReturns() {
    show(destination = true, states = listOf("running", "running", "hold"))
    compose.onNodeWithContentDescription("Switch terminal").performClick()
    compose.onNodeWithText("bash").performClick()
    compose.waitForIdle()
    rig.waitFor("Connected")
    assertEquals("term-2", streams.last().request.payload.string("terminalId"))
    compose.onNodeWithText("bash").assertExists()
    rig.host.refuseUpgrades = 503
    rig.host.killAll()
    rig.waitFor("Reconnecting")
    viewport.assertExists()
    compose.onNodeWithText("bash").assertExists()
    compose.onNodeWithTag("terminal-input").assertDoesNotExist()
    rig.host.refuseUpgrades = null
    rig.core.network(dev.deepu.fast.core.runtime.NetworkEvent.Available)
    rig.waitFor { streams.size == 3 }
    val stream = streams.last()
    val payload = stream.request.payload
    assertEquals("term-2", payload.string("terminalId"))
    assertFalse("cwd" in payload || "restartIfNotRunning" in payload)
    compose.onNodeWithTag("terminal-input").assertDoesNotExist()
    stream.emit(Json.parseToJsonElement("""{"type":"snapshot","snapshot":{"threadId":"thread-1","terminalId":"term-2",
      "cwd":"/workspace","worktreePath":null,"status":"running","exitCode":null,"exitSignal":null,"label":"bash","updatedAt":"now","pid":77,"history":"ready"}}"""))
    rig.waitFor("Connected")
    compose.onNodeWithTag("terminal-input").performTextInput("x")
    rig.waitFor { writes().isNotEmpty() }
    assertEquals("term-2", rig.host.requestsFor("terminal.write").single().payload.string("terminalId"))
  }

  @Test fun reconnectBeforeFirstSnapshotCanStillLaunchTheMissingShell() {
    show(states = listOf("hold", "running"), defaultMissing = true)
    compose.onNodeWithContentDescription("Reconnect").performClick()
    rig.waitFor("Connected")
    assertEquals(2, streams.size)
    assertEquals("/workspace", streams.last().request.payload.string("cwd"))
    assertEquals("term-1", streams.last().request.payload.string("terminalId"))
  }

  @Test fun reconnectAfterSnapshotCannotRecreateARemotelyClosedShell() {
    show(states = listOf("starting", "running"))
    rig.waitFor("Starting")
    compose.onNodeWithContentDescription("Reconnect").performClick()
    rig.waitFor("Connected")
    assertEquals(2, streams.size)
    assertFalse("cwd" in streams.last().request.payload)
    assertFalse("restartIfNotRunning" in streams.last().request.payload)
  }

  @Test fun browsingShowsJumpAndBackLeavesTheShellRunning() {
    show((1..100).joinToString("\r\n") { "row $it" })
    viewport.performTouchInput { swipeDown() }
    rig.waitFor(TerminalWords.Jump)
    compose.onNodeWithText(TerminalWords.Jump).performClick()
    rig.waitFor { !rig.shows(TerminalWords.Jump) }
    compose.onNodeWithContentDescription("Switch terminal").performClick()
    compose.onNodeWithText("Clear").performClick()
    rig.waitFor { rig.host.requestsFor("terminal.clear").size == 1 }
    compose.onNodeWithContentDescription("Back").performClick()
    compose.waitForIdle()
    rig.waitFor { !streams.first().open }
    assertTrue(rig.host.requestsFor("terminal.close").isEmpty())
  }

  @Test fun outputKeepsTheBrowsedRowInPlaceUntilJumpingToLiveOutput() {
    val parser = AnsiParser(TerminalGrid(24, 20))
    parser.feed((1..100).joinToString("\r\n") { "row $it" })
    val frame = mutableStateOf(TerminalFrame(parser.grid.snapshot()))
    compose.setContent {
      FastThemeProvider(false) {
        TerminalCanvas(frame, TerminalCursor.Block, {}, { offset ->
          frame.value = TerminalFrame(parser.grid.snapshot(offset))
        }, Modifier.fillMaxSize())
      }
    }
    viewport.performTouchInput { swipeDown() }
    compose.waitForIdle()
    val before = frame.value.screen
    assertTrue(before.offset > 0)
    compose.runOnIdle {
      parser.feed("\r\nnext")
      frame.value = TerminalFrame(parser.grid.snapshot(before.offset))
    }
    compose.waitForIdle()
    assertEquals(before.offset + 1, frame.value.screen.offset)
    assertEquals(before[0].text(), frame.value.screen[0].text())
    compose.onNodeWithText(TerminalWords.Jump).performClick()
    compose.waitForIdle()
    assertEquals(0, frame.value.screen.offset)
    assertEquals("next", frame.value.screen[19].text().trimEnd())
    viewport.performTouchInput { swipeDown() }
    compose.waitForIdle()
    assertTrue(frame.value.screen.offset > 0)
    compose.runOnIdle {
      parser.reset()
      parser.feed((1..101).joinToString("\r\n") { "replay $it" })
      frame.value = TerminalFrame(parser.grid.snapshot())
    }
    compose.waitForIdle()
    compose.onNodeWithText(TerminalWords.Jump).assertDoesNotExist()
    assertEquals(0, frame.value.screen.offset)
  }

  @Test fun shorterReplayReturnsFromHistoryToTheNewPromptOnAnOversizedGrid() {
    val parser = AnsiParser(TerminalGrid(40, 60))
    parser.feed("\r\n".repeat(99) + "\u001b[Hready")
    val frame = mutableStateOf(TerminalFrame(parser.grid.snapshot()))
    compose.setContent {
      FastThemeProvider(false) {
        TerminalCanvas(frame, TerminalCursor.Block, {}, { offset ->
          frame.value = TerminalFrame(parser.grid.snapshot(offset))
        }, Modifier.height(362.dp))
      }
    }
    viewport.performTouchInput { swipeDown(durationMillis = 1000) }
    compose.waitForIdle()
    assertEquals(40, frame.value.screen.scrollback)
    assertTrue(frame.value.screen.offset in 1..38)
    compose.onNodeWithText(TerminalWords.Jump).assertExists()
    compose.runOnIdle {
      parser.reset()
      parser.feed("cleared\r\n\u001b[48;5;196mprompt")
      frame.value = TerminalFrame(parser.grid.snapshot())
    }
    compose.waitForIdle()
    assertTrue("New prompt should be visible after replay", hasRedMarker())
    compose.onNodeWithText(TerminalWords.Jump).assertDoesNotExist()
  }

  @Test fun switchAndNewDetachOnlyTheViewerAndCloseTargetsTheSelectedSession() {
    show()
    compose.onNodeWithContentDescription("Switch terminal").performClick()
    rig.waitFor("bash")
    compose.onNode(hasText("zsh") and isSelected()).assertExists()
    compose.onNodeWithText("bash").performClick()
    compose.waitForIdle()
    rig.waitFor("Connected")
    assertEquals(2, streams.size)
    rig.waitFor { !streams.first().open }
    assertEquals("term-2", streams[1].request.payload.string("terminalId"))
    assertFalse("cwd" in streams[1].request.payload)
    assertEquals(streams.first().request.payload["cols"], streams[1].request.payload["cols"])
    compose.onNodeWithContentDescription("New terminal").performClick()
    compose.waitForIdle()
    rig.waitFor("Connected")
    assertEquals(3, streams.size)
    rig.waitFor { !streams[1].open }
    val newId = streams.last().request.payload.string("terminalId")
    assertTrue(newId !in listOf("term-1", "term-2"))
    assertEquals("/workspace", streams.last().request.payload.string("cwd"))
    assertEquals(1, rig.host.requestsFor("subscribeTerminalMetadata").size)
    assertTrue(rig.host.requestsFor("terminal.close").isEmpty())
    compose.onNodeWithContentDescription("Switch terminal").performClick()
    compose.onNodeWithText("Close terminal").performClick()
    compose.waitForIdle()
    rig.waitFor { !visible.value }
    assertEquals(newId, rig.host.requestsFor("terminal.close").single().payload.string("terminalId"))
  }

  @Test fun reconnectAndExplicitRestartGateInputUntilRunning() {
    show(states = listOf("hold", "exited", "error", "running"))
    rig.waitFor("Reconnecting")
    compose.onNodeWithTag("terminal-input").assertDoesNotExist()
    compose.onNodeWithContentDescription("Reconnect").performClick()
    rig.waitFor("Exited")
    assertEquals("/workspace", streams.last().request.payload.string("cwd"))
    assertFalse("restartIfNotRunning" in streams.last().request.payload)
    compose.onNodeWithContentDescription("Restart").performClick()
    rig.waitFor("Error")
    assertEquals("true", streams.last().request.payload["restartIfNotRunning"].toString())
    compose.onNodeWithTag("terminal-input").assertDoesNotExist()
    compose.onNodeWithContentDescription("Restart").performClick()
    rig.waitFor("Connected")
    compose.onNodeWithTag("terminal-input").assertExists()
  }

  @Test fun observersCanSwitchButNeverResizeOrMutate() {
    show(writable = false)
    rig.waitFor("Read only")
    compose.onNodeWithTag("terminal-input").assertDoesNotExist()
    compose.onNodeWithText("Clear").assertDoesNotExist()
    compose.onNodeWithContentDescription("New terminal").assertDoesNotExist()
    compose.onNodeWithContentDescription("Switch terminal").performClick()
    compose.onNodeWithText("Close terminal").assertDoesNotExist()
    compose.onNodeWithText("bash").performClick()
    compose.waitForIdle()
    rig.waitFor("Connected")
    assertEquals(2, streams.size)
    assertTrue(streams.all { it.request.tag == "terminal.observe" })
    assertTrue(rig.host.requestsFor("terminal.resize").isEmpty())
  }

  @Test fun paletteAndCellPositionsPreserveWideGlyphsCombiningMarksAndCursorModes() {
    val painter = TerminalPainter(26f, LightTheme.colors)
    val parser = AnsiParser(TerminalGrid(8, 1))
    parser.feed("\u001b[48;2;22;44;66m界\u001b[48;5;196me\u0301\u001b[48;5;244m \u001b[0;7;34m \u001b[0m")
    val bitmap = Bitmap.createBitmap(300, 60, Bitmap.Config.ARGB_8888)
    fun pixel(col: Int, fraction: Float = .5f, height: Float = .05f) =
      bitmap.getPixel(((col + fraction) * painter.cellWidth).toInt(), (painter.cellHeight * height).toInt())
    for (shape in TerminalCursor.entries) {
      bitmap.eraseColor(Color.TRANSPARENT)
      painter.draw(Canvas(bitmap), parser.grid.snapshot(), shape, 0, 0f)
      assertEquals(Color.rgb(22, 44, 66), pixel(0))
      assertEquals(pixel(0), pixel(1))
      assertEquals(Color.RED, pixel(2))
      assertEquals(Color.rgb(128, 128, 128), pixel(3))
      assertNotEquals(Color.TRANSPARENT, pixel(4))
      assertNotEquals(Color.TRANSPARENT, pixel(5, .05f, .95f))
    }
    parser.feed("\u001b[?25l")
    bitmap.eraseColor(Color.TRANSPARENT)
    painter.draw(Canvas(bitmap), parser.grid.snapshot(), TerminalCursor.Block, 0, 0f)
    assertEquals(Color.TRANSPARENT, pixel(5, .05f, .95f))
  }

  @Test fun lightStatusTextMeetsNormalTextContrast() {
    val colors = LightTheme.colors
    for (tint in listOf(colors.statusEmerald, colors.dangerForeground, colors.warningForeground, colors.foregroundMuted)) {
      val background = tint.copy(alpha = .12f).compositeOver(colors.header)
      val contrast = (background.luminance() + .05f) / (colors.terminalInk(tint).luminance() + .05f)
      assertTrue("Status contrast $contrast", contrast >= 4.5f)
    }
    assertTrue((colors.screen.luminance() + .05f) / (colors.dangerForeground.luminance() + .05f) >= 4.5f)
  }

  @Test fun rendersStyledShellInBothThemes() {
    show(listOf(
      "\u001b[1;32m~/workspace\u001b[0m  \u001b[36mmain\u001b[0m",
      "$ git status --short",
      " \u001b[33mM\u001b[0m src/console.kt",
      " \u001b[32mA\u001b[0m src/keys.kt",
      "",
      "$ ./verify",
      "\u001b[1;34mRunning checks\u001b[0m",
      "\u001b[38;5;36m✓\u001b[0m Color and style",
      "\u001b[38;5;36m✓\u001b[0m Unicode  \u001b[3mCafe\u0301  東京\u001b[0m",
      "\u001b[38;5;36m✓\u001b[0m \u001b[4mKeyboard input\u001b[0m",
      "",
      "\u001b[7;32m PASS \u001b[0m  \u001b[38;2;30;160;120m3 checks complete\u001b[0m",
      "",
      "\u001b[1;32m~/workspace\u001b[0m  \u001b[36mmain\u001b[0m",
      "$ ",
    ).joinToString("\r\n"))
    for (night in listOf(false, true)) {
      compose.runOnIdle { dark.value = night }
      compose.mainClock.advanceTimeBy(250)
      val bounds = viewport.fetchSemanticsNode().boundsInWindow
      compose.runOnIdle {
        val view = compose.activity.window.decorView
        val bitmap = Bitmap.createBitmap(view.width, view.height, Bitmap.Config.ARGB_8888)
        view.draw(Canvas(bitmap))
        val left = bounds.left.toInt()
        val top = bounds.top.toInt()
        val paper = bitmap.getPixel(left, top)
        assertTrue((left until left + 48).any { x -> (top until top + 40).any { y -> bitmap.getPixel(x, y) != paper } })
        val folder = System.getenv("TERMINAL_SHOTS") ?: return@runOnIdle
        File(folder, if (night) "dark.png" else "light.png").outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
      }
    }
  }
}
