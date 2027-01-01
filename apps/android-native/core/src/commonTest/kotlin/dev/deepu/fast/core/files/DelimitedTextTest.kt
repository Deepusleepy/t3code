package dev.deepu.fast.core.files

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class DelimitedTextTest {
  private fun parse(text: String, delimiter: Char = ','): DelimitedTable {
    var index = 0
    return readDelimited(delimiter) { text.getOrNull(index++)?.code ?: -1 }
  }

  @Test
  fun readsQuotesEscapesNewlinesAndEmptyFields() {
    val result = parse("\uFEFFname,notes,tag\r\n\"A, B\",\"one\r\n\"\"two\"\"\",\r\n,,")
    assertEquals(listOf(listOf("name", "notes", "tag"), listOf("A, B", "one\r\n\"two\"", ""), listOf("", "", "")), result.rows)
    assertFalse(result.truncated)
    assertEquals(listOf(listOf("a", "b\tc")), parse("a\t\"b\tc\"", '\t').rows)
    assertFailsWith<IllegalArgumentException> { parse("\"unfinished") }
    assertTrue(parse("").rows.isEmpty())
  }

  @Test
  fun boundsRowsColumnsFieldsAndInputWithoutReadingTheRest() {
    assertFalse(parse("a\r\n".repeat(500)).truncated)
    val rows = parse("x\n".repeat(501))
    assertEquals(500, rows.rows.size)
    assertTrue(rows.truncated)
    val wide = parse("a,".repeat(32) + "b\n" + "c".repeat(8192))
    assertTrue(wide.truncated)
    assertEquals(32, wide.rows.first().size)
    assertEquals(2048, wide.rows.last().single().length)
    var reads = 0
    assertTrue(readDelimited(',') { reads++; 'x'.code }.truncated)
    assertTrue(reads <= 2 * 1024 * 1024 + 1)
  }
}
