package dev.deepu.fast.core.persist

import dev.deepu.fast.core.net.array
import dev.deepu.fast.core.net.bool
import dev.deepu.fast.core.net.long
import dev.deepu.fast.core.net.string
import dev.deepu.fast.core.wire.JsonWriter
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

class BlobFormatPerfTest {
  private enum class Kind(override val code: Int) : StableCode { User(1), Assistant(2), Tool(3), Reasoning(4), Approval(5), Notice(6) }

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

  private fun encodeJson(rows: List<Row>): String =
    buildString(rows.size * 256) {
      append('[')
      for (i in rows.indices) {
        if (i > 0) append(',')
        val r = rows[i]
        append("{\"id\":")
        JsonWriter.quote(this, r.id)
        append(",\"kind\":")
        JsonWriter.quote(this, r.kind.name)
        append(",\"text\":")
        JsonWriter.quote(this, r.text)
        append(",\"createdAtMs\":").append(r.createdAtMs)
        append(",\"revision\":").append(r.revision)
        append(",\"streaming\":").append(r.streaming)
        append(",\"parent\":")
        if (r.parent == null) append("null") else JsonWriter.quote(this, r.parent)
        append(",\"tags\":[")
        for (t in r.tags.indices) {
          if (t > 0) append(',')
          JsonWriter.quote(this, r.tags[t])
        }
        append("]}")
      }
      append(']')
    }

  private fun decodeJson(text: String): List<Row> {
    val arr = json.parseToJsonElement(text) as JsonArray
    return arr.map { elem ->
      val o = elem as JsonObject
      Row(
        id = o.string("id")!!,
        kind = Kind.valueOf(o.string("kind")!!),
        text = o.string("text")!!,
        createdAtMs = o.long("createdAtMs")!!,
        revision = o.long("revision")!!,
        streaming = o.bool("streaming")!!,
        parent = o.string("parent"),
        tags = o.array("tags")!!.map { (it as JsonPrimitive).content },
      )
    }
  }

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
      val text = encodeJson(dataset.rows)
      assertEquals(dataset.rows, decode(blob))
      assertEquals(dataset.rows, decodeJson(text))
      val perRound = maxOf(5, 20_000 / dataset.rows.size)
      repeat(3) {
        medianNsPerOp(10, perRound) { decode(blob).size }
        medianNsPerOp(10, perRound) { decodeJson(text).size }
        medianNsPerOp(10, perRound) { encode(dataset.rows).size }
        medianNsPerOp(10, perRound) { encodeJson(dataset.rows).length }
      }
      val blobDecode = medianNsPerOp(31, perRound) { decode(blob).size }
      val jsonDecode = medianNsPerOp(31, perRound) { decodeJson(text).size }
      val blobEncode = medianNsPerOp(31, perRound) { encode(dataset.rows).size }
      val jsonEncode = medianNsPerOp(31, perRound) { encodeJson(dataset.rows).length }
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
