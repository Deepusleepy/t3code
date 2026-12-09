package t3.perf.core

import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class CoreTest {
  @Test fun pairingLink() {
    val link = PairingLink.parse("http://10.0.2.2:34527/#token=2UWNDN5AS68V")
    assertEquals("http://10.0.2.2:34527", link.httpBase)
    assertEquals("2UWNDN5AS68V", link.credential)
  }

  @Test fun streamingMarkdownParsesOnlyTail() {
    val full = buildString {
      repeat(200) { append("Paragraph $it with **bold** and `code`.\n\n") }
      append("```kotlin\nval x = 1\n\nval y = 2\n```\n\nlast line")
    }
    val md = StreamingMarkdown()
    var maxParsed = 0
    var i = 0
    while (i < full.length) {
      i = minOf(full.length, i + 7)
      md.update(full.substring(0, i))
      maxParsed = maxOf(maxParsed, md.lastParsedChars)
    }
    val reference = Markdown.blocks(full)
    assertEquals(reference.size, md.stableBlocks.size + md.tail.size)
    assertTrue(maxParsed < 200, "tail parse stayed bounded: $maxParsed")
  }

  @Test fun live() {
    val link = System.getenv("T3_PAIRING_URL") ?: return
    val http = RpcSocket.defaultHttp()
    val session = T3Auth.pair(http, PairingLink.parse(link))
    val store = MemoryRowStore()
    val shellDone = CountDownLatch(1)
    val threadDone = CountDownLatch(1)
    var threadId: String? = null
    val t0 = System.nanoTime()
    val sync = T3Sync(http, session, store, object : T3Sync.Listener {
      override fun onConnection(state: String) = println("conn $state +${(System.nanoTime() - t0) / 1_000_000}ms")
      override fun onThreads(rows: List<ThreadRow>) {
        println("threads ${rows.size}: ${rows.take(3).map { it.title }}")
        if (threadId == null) threadId = rows.firstOrNull()?.id
      }
      override fun onShellSynchronized() = shellDone.countDown()
      override fun onTimelineReplaced(threadId: String, rows: List<ItemRow>) =
        println("timeline $threadId ${rows.size} rows: ${rows.map { it.type }}")
      override fun onThreadSynchronized(threadId: String) = threadDone.countDown()
    }, log = { println("log: $it") })
    sync.start()
    assertTrue(shellDone.await(20, TimeUnit.SECONDS))
    println("shell synchronized +${(System.nanoTime() - t0) / 1_000_000}ms, store=${store.readThreads().size}, cursor=${store.cursor(CursorKeys.SHELL)}")
    sync.openThread(threadId!!)
    assertTrue(threadDone.await(20, TimeUnit.SECONDS))
    val items = store.readItems(threadId!!)
    println("thread synchronized, items=${items.size} cursor=${store.cursor(CursorKeys.thread(threadId!!))}")
    items.forEach { println("  ${it.position} ${it.type} ${it.text.take(60).replace('\n', ' ')}") }
    assertTrue(items.isNotEmpty())
    sync.stop()
  }
}
