package dev.deepu.fast.core.evidence

import dev.deepu.fast.core.lane.wire.TurnItemAnswer
import dev.deepu.fast.core.testing.Golden
import dev.deepu.fast.core.wire.JsonReader
import dev.deepu.fast.core.wire.JsonWriter
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull

class ItemBodyReaderTest {
  private fun bodyOf(item: String) = ItemBodyReader.read(item)?.body

  private fun lines(section: BodySection?) = assertNotNull(section).lines.let { lines -> List(lines.count) { lines.line(it) } }

  private fun tones(section: BodySection?) = assertNotNull(section).lines.let { lines -> List(lines.count) { lines.tone(it) } }

  private fun item(type: String, fields: String, status: String = "completed") = """{"id":"i1","threadId":"t1","status":"$status","startedAt":"2026-12-15T08:00:00.000Z","updatedAt":"2026-12-15T08:00:00.000Z","type":"$type",$fields}"""

  @Test
  fun aCommandShowsItsOutputAsATerminalDrewItAndSaysTheHostCutTheRest() {
    val item = TurnItemAnswer.read(JsonReader(Golden.text("plain/TurnItemAnswer"))).item!!
    val output = bodyOf(item)!!.section(SectionKind.Output)
    assertEquals(listOf("FAIL src/feed.test.ts", "  ✗ keeps the anchor"), lines(output))
    assertEquals(Cut.Host, output!!.cut)
  }

  @Test
  fun aCommandThatPrintedNothingHasAnEmptyBody() {
    assertEquals(true, bodyOf(item("command_execution", """"input":"true","output":"  \n""""))!!.isEmpty)
  }

  @Test
  fun aFileChangeShowsItsPatchLineByLine() {
    val diff = "--- a/feed.kt\n+++ b/feed.kt\n@@ -1,2 +1,2 @@\n keep\n-old\n+new\n"
    val patch = bodyOf(item("file_change", """"diffStr":${JsonWriter.quote(diff)}"""))!!.section(SectionKind.Patch)
    assertEquals(listOf("--- a/feed.kt", "+++ b/feed.kt", "@@ -1,2 +1,2 @@", " keep", "-old", "+new"), lines(patch))
    assertEquals(listOf(LineTone.Heading, LineTone.Heading, LineTone.Hunk, LineTone.Plain, LineTone.Removed, LineTone.Added), tones(patch))
  }

  @Test
  fun aFailedEditShowsWhyInsteadOfAPatch() {
    val body = bodyOf(item("file_change", """"diffStr":"old_string not found in file"""", status = "failed"))!!
    assertEquals(listOf("old_string not found in file"), lines(body.section(SectionKind.Error)))
    assertNull(body.section(SectionKind.Patch))
  }

  @Test
  fun anEditWithoutADiffShowsWhatItReplaced() {
    val patch = bodyOf(item("file_change", """"oldStr":"a\nb","newStr":"c""""))!!.section(SectionKind.Patch)
    assertEquals(listOf("-a", "-b", "+c"), lines(patch))
  }

  @Test
  fun fileSearchHitsSitUnderOneHeadingPerFileInTheOrderFound() {
    val results = """[{"fileName":"a.kt","line":3,"column":7,"preview":"val x = 1  "},{"fileName":"b.kt","line":9,"preview":"x()"},{"fileName":"a.kt","line":12,"preview":"x + 1"}]"""
    val section = bodyOf(item("file_search", """"pattern":"x","results":$results"""))!!.section(SectionKind.Results)
    assertEquals(listOf("a.kt", "3:7: val x = 1", "12: x + 1", "", "b.kt", "9: x()"), lines(section))
    assertEquals(LineTone.Heading, tones(section)[4])
  }

  @Test
  fun aFileListStaysOnePathPerLine() {
    val section = bodyOf(item("file_search", """"results":[{"fileName":"a.kt"},{"fileName":"b.kt"}]"""))!!.section(SectionKind.Results)
    assertEquals(listOf("a.kt", "b.kt"), lines(section))
  }

  @Test
  fun aFailedSearchShowsTheHostsMessage() {
    val body = bodyOf(item("file_search", """"results":[{"fileName":"/repo","preview":"{\"message\":\"rg: bad regex\"}"}]""", status = "failed"))!!
    assertEquals(listOf("rg: bad regex"), lines(body.section(SectionKind.Error)))
  }

  @Test
  fun webResultsShowTitleAddressAndSnippet() {
    val section = bodyOf(item("web_search", """"results":[{"title":"Kotlin","url":"https://kotlinlang.org","snippet":"A language"},{"url":"https://x.dev"}]"""))!!.section(SectionKind.Results)
    assertEquals(listOf("Kotlin", "https://kotlinlang.org", "A language", "", "https://x.dev"), lines(section))
  }

  @Test
  fun aPreviewKeepsBlankToolInputLinesButDoesNotInventARowAfterTheLastNewline() {
    for (ending in listOf("\n", "\r\n")) {
      val rows = List(GLANCE_LINES - 1) { if (it == 1 || it == GLANCE_LINES - 2) "" else "line $it" }
      val value = rows.joinToString(ending, postfix = ending)
      val body = bodyOf(item("dynamic_tool", """"input":{"note":${JsonWriter.quote(value)}}"""))!!
      val input = assertNotNull(body.section(SectionKind.Input))
      assertEquals(listOf("note:") + rows, lines(input))
      assertEquals(listOf(LineTone.Muted) + rows.map { LineTone.Plain }, tones(input))
      assertEquals("note:\n$value", input.lines.text)
    }
  }

  @Test
  fun aToolShowsItsArgumentsAndItsTextOutputWithJsonLaidOutAsWritten() {
    val output = """[{"type":"text","text":"{\"n\":1.50,\"n\":2,\"ok\":true}"}]"""
    val body = bodyOf(item("dynamic_tool", """"toolName":"probe","input":{"path":"a.kt","limit":2,"note":"line1\nline2"},"output":$output"""))!!
    assertEquals(listOf("path: a.kt", "limit: 2", "note:", "line1", "line2"), lines(body.section(SectionKind.Input)))
    assertEquals(listOf("{", "  \"n\": 1.50,", "  \"n\": 2,", "  \"ok\": true", "}"), lines(body.section(SectionKind.Output)))
  }

  @Test
  fun anAppToolShowsItsResultNotTheAppItRendersIn() {
    val output = """{"t3McpApp":{"uri":"ui://app"},"result":{"content":[{"type":"text","text":"hi"}],"structuredContent":{}}}"""
    assertEquals(listOf("hi"), lines(bodyOf(item("dynamic_tool", """"output":$output"""))!!.section(SectionKind.Output)))
  }

  @Test
  fun aSummarizedToolInputSaysTheHostKeptTheRest() {
    val body = bodyOf(item("dynamic_tool", """"input":{"summary":"{\"html\":\"<div>…","truncated":true}"""))!!
    val input = body.section(SectionKind.Input)
    assertEquals(listOf("{\"html\":\"<div>…"), lines(input))
    assertEquals(Cut.Host, input!!.cut)
  }

  @Test
  fun aToolThatViewedAnImageNamesItsPathAndShowsNoImagePlaceholder() {
    val output = """{"content":[{"type":"image","data":"…"}],"structuredContent":{"type":"image"}}"""
    val body = bodyOf(item("dynamic_tool", """"input":{"file_path":"shot.png"},"viewedImagePath":"/repo/shot.png","output":$output"""))!!
    assertEquals("/repo/shot.png", body.viewedImage)
    assertNull(body.section(SectionKind.Output))
  }

  @Test
  fun aHostCutMarkerInsideMixedOutputIsReadAsACutNotShown() {
    val cut = "tail\n… output truncated for transport"
    val output = """[{"type":"text","text":${JsonWriter.quote(cut)}},{"type":"image","data":"…"}]"""
    val body = bodyOf(item("dynamic_tool", """"input":${JsonWriter.quote("{\"html\": \"$cut")},"output":$output"""))!!
    val section = body.section(SectionKind.Output)!!
    assertEquals(listOf("tail", "[image]"), lines(section))
    assertEquals(Cut.Host, section.cut)
    val input = body.section(SectionKind.Input)!!
    assertEquals(listOf("{\"html\": \"tail"), lines(input))
    assertEquals(Cut.Host, input.cut)
  }

  @Test
  fun textThatIsNotJsonStaysAsWritten() {
    assertEquals("[not json] done", ItemBodyReader.prettyJsonText("[not json] done"))
    assertEquals("{\n  \"a\": 1\n}\n\n[\n  2\n]", ItemBodyReader.prettyJsonText("{\"a\":1}\n[2]"))
  }
}
