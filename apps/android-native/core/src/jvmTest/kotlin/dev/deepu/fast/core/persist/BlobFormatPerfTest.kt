package dev.deepu.fast.core.persist

import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json

class BlobFormatPerfTest {
  @Serializable
  private enum class Kind(override val code: Int) : StableCode { User(1), Assistant(2), Tool(3), Reasoning(4), Approval(5), Notice(6) }

  @Serializable
  private data class Row(
    val id: String,
    val kind: Kind,
    val text: String,
    val createdAtMs: Long,
    val revision: Long,
    val streaming: Boolean,
    val parent: String?,
    val tags: List<String>,
  )

  private class Dataset(val name: String, val rows: List<Row>)

  private val format = 1
  private val json = Json
  private val serializer = ListSerializer(Row.serializer())

  private fun rows(count: Int, text: (Int) -> String) =
    List(count) { index ->
      Row("row-$index", Kind.entries[index % Kind.entries.size], text(index), 1_765_800_000_000L + index * 1_000L, index.toLong(), index == count - 1, if (index % 3 == 0) null else "row-${index - 1}", listOf("turn-${index / 4}", "status"))
    }

  private val ascii = "Lorem ipsum dolor sit amet, consectetur adipiscing elit, sed do eiusmod tempor incididunt ut labore et dolore magna aliqua. "
  private val mixed = "Résumé für Zoë, 漢字かな交じり文, emoji 😀🚀 and plain words between them. "

  private val datasets =
    listOf(
      Dataset("paint, 40 ascii rows", rows(40) { ascii.repeat(1 + it % 3) }),
      Dataset("resume, 500 ascii rows", rows(500) { ascii.repeat(1 + it % 4) }),
      Dataset("resume, 500 mixed utf-8 rows", rows(500) { mixed.repeat(1 + it % 4) }),
    )

  private fun encode(rows: List<Row>): Blob =
    BlobWriter(format, capacity = 64 * 1024)
      .apply {
        list(rows) { row ->
          string(row.id)
          code(row.kind)
          string(row.text)
          long(row.createdAtMs)
          long(row.revision)
          bool(row.streaming)
          nullable(row.parent) { string(it) }
          list(row.tags) { string(it) }
        }
      }
      .toBlob()

  private fun decode(blob: Blob): List<Row> =
    BlobReader(blob, format).run {
      list { Row(string(), code(Kind.entries), string(), long(), long(), bool(), nullable { string() }, list { string() }) }.also { end() }
    }

  private inline fun medianNsPerOp(rounds: Int, perRound: Int, op: () -> Int): Double {
    val samples = DoubleArray(rounds)
    var sink = 0
    for (round in 0 until rounds) {
      val start = System.nanoTime()
      repeat(perRound) { sink += op() and 1 }
      samples[round] = (System.nanoTime() - start).toDouble() / perRound
    }
    check(sink >= 0)
    samples.sort()
    return samples[rounds / 2]
  }

  @Test
  fun blobDecodeIsAtLeastAsFastAsJson() {
    val report = StringBuilder("dataset | blob bytes | json bytes | blob decode µs | json decode µs | blob encode µs | json encode µs\n")
    val slower = ArrayList<String>()
    for (dataset in datasets) {
      val blob = encode(dataset.rows)
      val text = json.encodeToString(serializer, dataset.rows)
      assertEquals(dataset.rows, decode(blob))
      assertEquals(dataset.rows, json.decodeFromString(serializer, text))
      val perRound = maxOf(5, 20_000 / dataset.rows.size)
      repeat(3) {
        medianNsPerOp(10, perRound) { decode(blob).size }
        medianNsPerOp(10, perRound) { json.decodeFromString(serializer, text).size }
        medianNsPerOp(10, perRound) { encode(dataset.rows).size }
        medianNsPerOp(10, perRound) { json.encodeToString(serializer, dataset.rows).length }
      }
      val blobDecode = medianNsPerOp(31, perRound) { decode(blob).size }
      val jsonDecode = medianNsPerOp(31, perRound) { json.decodeFromString(serializer, text).size }
      val blobEncode = medianNsPerOp(31, perRound) { encode(dataset.rows).size }
      val jsonEncode = medianNsPerOp(31, perRound) { json.encodeToString(serializer, dataset.rows).length }
      report.appendLine(
        "${dataset.name} | ${blob.size} | ${text.encodeToByteArray().size} | ${"%.1f".format(blobDecode / 1e3)} | ${"%.1f".format(jsonDecode / 1e3)} | ${"%.1f".format(blobEncode / 1e3)} | ${"%.1f".format(jsonEncode / 1e3)}"
      )
      if (blobDecode > jsonDecode) slower += dataset.name
    }
    val out = File("build/perf/blob-format.txt")
    out.parentFile.mkdirs()
    out.writeText(report.toString())
    println(report)
    assertTrue(slower.isEmpty(), "blob decode slower than JSON for $slower\n$report")
  }
}
