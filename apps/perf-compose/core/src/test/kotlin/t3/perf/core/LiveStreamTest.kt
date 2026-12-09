package t3.perf.core

import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertTrue

/** Against scripts/perf/env.ts: T3_CONTROL=http://127.0.0.1:7357 */
class LiveStreamTest {
  @Test fun streamAndBigThreads() {
    val controlBase = System.getenv("T3_CONTROL") ?: return
    val http = RpcSocket.defaultHttp()
    fun control(path: String, post: Boolean = false): String =
      http.newCall(Request.Builder().url(controlBase + path).apply { if (post) post("".toRequestBody()) }.build())
        .execute().use { it.body!!.string() }
    val pairing = kotlinx.serialization.json.Json.parseToJsonElement(control("/pairing", post = true))["url"].str()!!
    val info = kotlinx.serialization.json.Json.parseToJsonElement(control("/info"))
    val session = T3Auth.pair(http, PairingLink.parse(pairing))
    println("env ${T3Auth.environmentId(http, session.httpBase)}")
    val store = MemoryRowStore()
    val synced = HashMap<String, CountDownLatch>()
    val done = CountDownLatch(1)
    var deltas = 0
    var resyncs = 0
    val shell = CountDownLatch(1)
    val sync = T3Sync(http, session, store, object : T3Sync.Listener {
      override fun onThreads(rows: List<ThreadRow>) = println("threads ${rows.size}")
      override fun onShellSynchronized() = shell.countDown()
      override fun onTimelineReplaced(threadId: String, rows: List<ItemRow>) =
        println("timeline $threadId ${rows.size} rows, types=${rows.groupingBy { it.type }.eachCount()}")
      override fun onItem(row: ItemRow, appended: String?) {
        if (appended != null) deltas++
        if (row.type == "assistant_message" && !row.streaming && row.text.length > 10_000) done.countDown()
      }
      override fun onThreadSynchronized(threadId: String) { synced[threadId]?.countDown() }
    }, log = { println("log: $it"); if (it.contains("resync")) resyncs++ }, boundedSnapshots = System.getenv("T3_BOUNDED") == "1")
    sync.start()
    assertTrue(shell.await(20, TimeUnit.SECONDS))
    val threads = info["threads"]!!
    for (key in listOf("rows3000", "rows400", "markdown", "stream")) {
      val id = threads[key].str()!!
      synced[id] = CountDownLatch(1)
      val t0 = System.nanoTime()
      sync.openThread(id)
      assertTrue(synced[id]!!.await(30, TimeUnit.SECONDS), "synced $key")
      println("$key synced in ${(System.nanoTime() - t0) / 1_000_000} ms: ${store.readItems(id).size} rows cursor=${store.cursor(CursorKeys.thread(id))}")
      if (key != "stream") sync.closeThread(id)
    }
    val t0 = System.nanoTime()
    println(control("/stream?ms=25&chunk=24&bytes=20000", post = true))
    assertTrue(done.await(120, TimeUnit.SECONDS), "stream finished")
    val streamId = threads["stream"].str()!!
    val last = store.readItems(streamId).last { it.type == "assistant_message" }
    println("stream done in ${(System.nanoTime() - t0) / 1_000_000} ms, deltas=$deltas resyncs=$resyncs, text=${last.text.length} chars")
    println(last.text.take(300))
    sync.stop()
  }
}
