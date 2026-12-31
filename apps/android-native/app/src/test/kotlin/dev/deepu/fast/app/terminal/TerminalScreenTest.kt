package dev.deepu.fast.app.terminal

import android.content.ClipData
import android.content.ClipboardManager
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.test.assertIsSelected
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
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.deepu.fast.app.AppRig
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

  private fun show(history: String = "", writable: Boolean = true, states: List<String> = listOf("running")) {
    val ref = rig.pair()
    val thread = ref.threadId.value
    fun summary(id: String, state: String) = """
      "threadId":"$thread","terminalId":"$id","cwd":"/workspace","worktreePath":null,
      "status":"$state","exitCode":null,"exitSignal":null,
      "label":"${if (id == "term-1") "zsh" else "bash"}","updatedAt":"now","pid":42,"hasRunningSubprocess":false
    """
    rig.host.onStream("subscribeTerminalMetadata") {
      val first = summary("term-1", "running")
      val second = summary("term-2", "running")
      it.emit(Json.parseToJsonElement("""{"type":"snapshot","terminals":[{$first},{$second}]}"""))
    }
    for (tag in listOf("terminal.attach", "terminal.observe")) {
      rig.host.onStream(tag) { stream ->
        val state = states.getOrElse(streams.size) { "running" }
        streams += stream
        if (state != "hold") {
          val fields = summary(checkNotNull(stream.request.payload.string("terminalId")), state)
          val data = JsonPrimitive(history)
          stream.emit(Json.parseToJsonElement("""{"type":"snapshot","snapshot":{$fields,"history":$data}}"""))
        }
      }
    }
    for (action in listOf("write", "resize", "clear", "close")) {
      rig.host.onCall("terminal.$action") { Reply.Success(JsonNull) }
    }
    compose.setContent {
      FastThemeProvider(dark.value) {
        if (visible.value) TerminalScreen(rig.core, ref, "/workspace", writable, { visible.value = false }, Modifier.padding(bottom = inset.value))
      }
    }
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
    assertEquals(expected, writes())
  }

  @Test fun plainPasteAndResizeFollowMeasuredViewportWithoutReattaching() {
    show()
    fun checkSize(count: Int) {
      compose.waitForIdle()
      compose.mainClock.advanceTimeBy(250)
      rig.waitFor { rig.host.requestsFor("terminal.resize").size >= count }
      val bounds = compose.onNodeWithTag("terminal-viewport", useUnmergedTree = true).fetchSemanticsNode().size
      val paint = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG or android.graphics.Paint.SUBPIXEL_TEXT_FLAG).apply {
        typeface = android.graphics.Typeface.MONOSPACE
        textSize = with(compose.density) { 13.sp.toPx() }
      }
      val height = kotlin.math.ceil(maxOf(paint.textSize * 1.32f, paint.descent() - paint.ascent()))
      val request = rig.host.requestsFor("terminal.resize").last().payload
      assertEquals((bounds.width / paint.measureText("M")).toInt(), request["cols"].toString().toInt())
      assertEquals((bounds.height / height).toInt(), request["rows"].toString().toInt())
    }
    checkSize(1)
    compose.runOnIdle { inset.value = 250.dp }
    checkSize(2)
    compose.runOnIdle { inset.value = 250.1.dp }
    compose.waitForIdle()
    compose.mainClock.advanceTimeBy(250)
    compose.onNodeWithTag("terminal-input").performTextInput("hello\nworld")
    rig.waitFor { writes().isNotEmpty() }
    assertEquals(listOf("hello\rworld"), writes())
    assertEquals(1, streams.size)
    assertEquals(2, rig.host.requestsFor("terminal.resize").size)
  }

  @Test fun browsingShowsJumpAndBackLeavesTheShellRunning() {
    show((1..100).joinToString("\r\n") { "row $it" })
    compose.onNodeWithTag("terminal-viewport", useUnmergedTree = true).performTouchInput { swipeDown() }
    rig.waitFor(TerminalWords.Jump)
    compose.onNodeWithText(TerminalWords.Jump).performClick()
    rig.waitFor { !rig.shows(TerminalWords.Jump) }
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
        TerminalCanvas(frame, TerminalCursor.Block, false, {}, { offset ->
          frame.value = TerminalFrame(parser.grid.snapshot(offset))
        }, Modifier.fillMaxSize())
      }
    }
    compose.onNodeWithTag("terminal-viewport", useUnmergedTree = true).performTouchInput { swipeDown() }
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
  }

  @Test fun switchAndNewDetachOnlyTheViewerAndCloseTargetsTheSelectedSession() {
    show()
    compose.onNodeWithContentDescription("Switch terminal").performClick()
    rig.waitFor("bash")
    compose.onNodeWithText("bash").performClick()
    compose.waitForIdle()
    rig.waitFor("Connected")
    assertEquals(2, streams.size)
    rig.waitFor { !streams.first().open }
    assertEquals("term-2", streams[1].request.payload.string("terminalId"))
    assertFalse("cwd" in streams[1].request.payload)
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
    compose.onNodeWithContentDescription("Terminal actions").performClick()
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
      val bounds = compose.onNodeWithTag("terminal-viewport", useUnmergedTree = true).fetchSemanticsNode().boundsInWindow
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
