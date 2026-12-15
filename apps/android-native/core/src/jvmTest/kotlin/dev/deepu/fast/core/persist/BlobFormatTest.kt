package dev.deepu.fast.core.persist

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class BlobFormatTest {
  private enum class Shipped(override val code: Int) : StableCode { Info(1), Warning(2), Error(3) }

  private enum class Reordered(override val code: Int) : StableCode { Debug(4), Error(3), Info(1), Warning(2) }

  private data class Row(val key: String, val level: Shipped, val revision: Long, val note: String?, val tags: List<String>)

  private fun write(row: Row, format: Int = 1): Blob =
    BlobWriter(format)
      .apply {
        string(row.key)
        code(row.level)
        long(row.revision)
        nullable(row.note) { string(it) }
        list(row.tags) { string(it) }
      }
      .toBlob()

  private fun read(blob: Blob, format: Int = 1): Row =
    BlobReader(blob, format).run { Row(string(), code(Shipped.entries), long(), nullable { string() }, list(max = 64) { string() }).also { end() } }

  @Test
  fun everyUtf16SequenceRoundTripsIncludingALoneSurrogateLeftByTruncation() {
    val emoji = "😀"
    val cut = "a".repeat(198) + emoji.substring(0, 1)
    val texts = listOf("", "plain", "é 漢字 $emoji", cut, emoji.substring(1) + "x", "\u0000￿", "${emoji}${emoji}")
    for (text in texts) {
      val row = Row(text, Shipped.Warning, Long.MIN_VALUE, text.ifEmpty { null }, listOf(text, ""))
      assertEquals(row, read(write(row)), text)
    }
    assertEquals(Row("k", Shipped.Error, -1, null, emptyList()), read(write(Row("k", Shipped.Error, -1, null, emptyList()))))
  }

  @Test
  fun codesSurviveReorderedAndAddedEntries() {
    val blob = BlobWriter(1).apply { code(Shipped.Warning) }.toBlob()
    assertEquals(Reordered.Warning, BlobReader(blob, 1).code(Reordered.entries))
  }

  @Test
  fun anotherFormatOrADamagedBlobIsRefusedWithoutCrashing() {
    val blob = write(Row("key", Shipped.Info, 7, "note", listOf("a", "b")))
    assertFailsWith<BlobFormatException> { read(blob, format = 2) }
    val bytes = blob.toByteArray()
    for (length in 0 until bytes.size) assertFailsWith<BlobFormatException>("prefix $length") { read(Blob.adopt(bytes.copyOf(length))) }
    assertFailsWith<BlobFormatException> { read(Blob.adopt(bytes + byteArrayOf(0))) }
    val hugeCount = BlobWriter(1).apply { count(Int.MAX_VALUE) }.toBlob()
    assertFailsWith<BlobFormatException> { BlobReader(hugeCount, 1).list { string() } }
    val unknownCode = BlobWriter(1).apply { int(99) }.toBlob()
    assertFailsWith<BlobFormatException> { BlobReader(unknownCode, 1).code(Shipped.entries) }
  }

  @Test
  fun asciiTextCostsOneBytePerCharacter() {
    val text = "x".repeat(1_000)
    assertTrue(BlobWriter(1).apply { string(text) }.toBlob().size <= 1_000 + 4)
  }
}
