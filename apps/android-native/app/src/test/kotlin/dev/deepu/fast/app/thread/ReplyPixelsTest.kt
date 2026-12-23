package dev.deepu.fast.app.thread

import android.graphics.Canvas
import androidx.activity.ComponentActivity
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.core.graphics.createBitmap
import dev.deepu.fast.app.theme.Fast
import dev.deepu.fast.app.theme.FastThemeProvider
import dev.deepu.fast.app.ui.AssistantMessage
import dev.deepu.fast.app.ui.AssistantPiece
import dev.deepu.fast.app.ui.AuthorLine
import dev.deepu.fast.app.ui.CutBlock
import dev.deepu.fast.core.EnvironmentId
import dev.deepu.fast.core.MessageId
import dev.deepu.fast.core.domain.TextChunks
import dev.deepu.fast.core.markdown.MarkdownParser
import dev.deepu.fast.core.present.AssistantMessageRow
import dev.deepu.fast.core.present.ReplyPieces
import kotlin.math.abs
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "w412dp-h2800dp-420dpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class ReplyPixelsTest {
  @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

  private val code = List(60) { "  val value$it = compute(\"$it\") // ${"wide ".repeat(it % 25)}" }.joinToString("\n")
  private val list = List(18) { "${it + 1}. **Item $it** ${"says a little more about it ".repeat(it % 4)}\n   - and `this$it`" }.joinToString("\n")

  private val table = "| Name | What **changed** | Time |\n| - | - | - |\n" + List(26) { "| **n$it** | ${"iiii ".repeat(it % 7)}${"W".repeat(it % 5)} | `${it * 37} ms` |" }.joinToString("\n")

  private val actions = TranscriptActions({}, {}, {}, {}, {}, { _, _ -> }, EnvironmentId("env"), { Modifier }, { AuthorLine("", null) })
  private val sentence = "The parser keeps its place while **text** arrives. "

  @Test
  fun aReplyInPiecesLooksLikeTheWholeOne() {
    val replies =
      mapOf(
        "code" to "Before\n\n```kotlin\n$code\n```\n\nAfter",
        "plain code" to "```\n$code\n```",
        "list" to "Before\n\n$list\n\nAfter",
        "table" to "Before\n\n$table\n\nAfter\n\n" + "More words about it. ".repeat(20),
        "paragraph" to "Before\n\n" + sentence.repeat(70).trim() + "\n\nAfter",
        "paragraph of lines" to List(28) { sentence.repeat(1 + it % 6).trim() }.joinToString("\n"),
        "mixed" to "## Done\n\nA **bold** claim with `code` and a [link](https://example.com).\n\n> quoted words\n\n---\n\n| a | b |\n| - | - |\n| 1 | two words |\n\n- one\n- two\n\n" + "More words about it. ".repeat(60),
      )
    var row by mutableStateOf(rowOf(replies.values.first()))
    var cut by mutableStateOf(false)
    var dark by mutableStateOf(false)
    compose.setContent {
      FastThemeProvider(dark) {
        Column(Modifier.fillMaxSize().background(Fast.colors.screen)) {
          val pieces = row.pieces
          if (!cut || pieces == null) AssistantMessage(row, final = true, actions)
          else {
            val cuts = remember(row) { List(row.blocks!!.size) { CutBlock() } }
            pieces.forEachIndexed { at, piece -> AssistantPiece(row, piece, first = at == 0, last = at == pieces.lastIndex, final = true, cuts::get, actions) }
          }
        }
      }
    }
    val problems = ArrayList<String>()
    for ((name, text) in replies) {
      for (theme in listOf(false, true)) {
        row = rowOf(text)
        dark = theme
        assertTrue(name, row.pieces!!.size > 1)
        cut = false
        val whole = pixels()
        cut = true
        val pieces = pixels()
        val wrong = whole.indices.filter { !looksLike(whole[it], pieces[it]) }
        if (wrong.isNotEmpty()) problems += "$name, dark $theme, ${wrong.size} pixels differ, first at row ${wrong.first() / width} column ${wrong.first() % width}"
      }
    }
    assertEquals(emptyList<String>(), problems)
  }

  @Test
  fun codeScrolledSidewaysStaysThereWhenTheReplyFinishesAndEveryPieceReachesItsWidestLine() {
    val lines = List(23) { "x".repeat(44) } + "漢".repeat(40) + "short" + List(23) { "y".repeat(43) } + "end"
    val sideways = Sideways(rowOf("```\n${lines.joinToString("\n")}\n```"))
    val whole = sideways.pixelsAtTheEnd()
    val place = sideways.share.sideways.value
    assertTrue("$place", place > 0)
    sideways.finish()
    assertLooksLike(whole, pixels())
    assertEquals(place, sideways.share.sideways.value)
    sideways.openFresh()
    assertLooksLike(whole, sideways.pixelsAtTheEnd())
  }

  @Test
  fun aCodeLineTooLongToShowWholeEndsWhereItsShownPartEndsOnceTheReplyFinishes() {
    val sideways = Sideways(rowOf("```\n${"x".repeat(ReplyPieces.CODE_CHARS * 3 / 2)}\n```"))
    sideways.pixelsAtTheEnd()
    sideways.finish()
    val finished = pixels()
    sideways.openFresh()
    assertLooksLike(sideways.pixelsAtTheEnd(), finished)
  }

  /** A streaming reply of one code block, whose pieces scroll sideways together. */
  private inner class Sideways(private val row: AssistantMessageRow) {
    private var shown by mutableStateOf(ReplyPieces.ofBlocks(row.blocks)!!)
    var share by mutableStateOf(CutBlock())
      private set

    init {
      compose.setContent {
        FastThemeProvider {
          Column(Modifier.fillMaxSize().background(Fast.colors.screen)) {
            shown.forEachIndexed { at, piece -> AssistantPiece(row, piece, first = at == 0, last = at == shown.lastIndex, final = true, { share }, actions) }
          }
        }
      }
    }

    fun finish() {
      shown = row.pieces!!
    }

    fun openFresh() {
      share = CutBlock()
    }

    fun pixelsAtTheEnd(): IntArray {
      compose.waitForIdle()
      compose.runOnIdle { share.sideways.dispatchRawDelta(1_000_000f) }
      return pixels()
    }
  }

  private fun assertLooksLike(whole: IntArray, now: IntArray) = assertEquals(0, whole.indices.count { !looksLike(whole[it], now[it]) })

  private var width = 1

  /** A rounded corner's edge may come out one step of 255 lighter in a frame of another height. */
  private fun looksLike(a: Int, b: Int): Boolean = (0..24 step 8).all { abs((a shr it and 0xFF) - (b shr it and 0xFF)) <= 1 }

  private fun rowOf(text: String) = AssistantMessageRow("a", null, MessageId("a"), TextChunks.of(text), MarkdownParser.parse(text), false)

  private fun pixels(): IntArray {
    compose.waitForIdle()
    val shot =
      compose.runOnIdle {
        val window = compose.activity.window.decorView
        createBitmap(window.width, window.height).also { window.draw(Canvas(it)) }
      }
    width = shot.width
    return IntArray(shot.width * shot.height).also { shot.getPixels(it, 0, shot.width, 0, 0, shot.width, shot.height) }
  }
}
