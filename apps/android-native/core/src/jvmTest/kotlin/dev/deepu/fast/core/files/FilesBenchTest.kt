package dev.deepu.fast.core.files

import dev.deepu.fast.core.fakehost.longSource
import java.lang.management.ManagementFactory
import kotlin.test.Test
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking

class FilesBenchTest {
  @Volatile private var sink = 0L
  private val mx = ManagementFactory.getThreadMXBean() as com.sun.management.ThreadMXBean

  private fun row(name: String, warmup: Int = 30, rounds: Int = 60, block: () -> Long) {
    val id = Thread.currentThread().id
    fun once(): Pair<Double, Long> {
      val before = mx.getThreadAllocatedBytes(id)
      val from = System.nanoTime()
      sink = sink xor block()
      return (System.nanoTime() - from) / 1_000.0 to mx.getThreadAllocatedBytes(id) - before
    }
    val first = once()
    repeat(warmup) { once() }
    val samples = List(rounds) { once() }
    val times = samples.map { it.first }.sorted()
    println("row %-46s first %9.1f µs  p50 %9.1f µs  p90 %9.1f µs  alloc %9.1f KB".format(name, first.first, times[rounds / 2], times[rounds * 9 / 10], samples.map { it.second }.sorted()[rounds / 2] / 1024.0))
  }

  @Test
  fun aLongFileAndABigTree() {
    val text = longSource(20_000)
    val source = SourceText(text)
    var colors = SourceColors.NONE
    runBlocking { SourceColors.scan("a.ts", text) { colors = it } }
    println("row files-0 sizes: ${source.lineCount} lines, ${text.length} characters, ${colors.count} colored runs, the last at ${colors.start(colors.count - 1)}")
    row("files-1 lines found") { SourceText(text).lineCount.toLong() }
    row("files-2 rows, one a line") { SourceRows.unwrapped(source).count.toLong() }
    row("files-3 rows wrapped at 48") { SourceRows.wrapped(source, 48).count.toLong() }
    row("files-4 first colors") { firstColors(text) }
    row("files-5 all colors") { runBlocking { var runs = 0L; SourceColors.scan("a.ts", text) { runs = it.count.toLong() }; runs } }
    row("files-6 find, 20,000 lines, common word") { runBlocking { findIn(text, "field").count.toLong() } }
    row("files-7 find, 20,000 lines, no match") { runBlocking { findIn(text, "zebra").count.toLong() } }
    val folders = HashMap<String, Folder>()
    folders[""] = Folder(List(20) { FileEntry("d$it", isFolder = true) }, reading = false)
    for (d in 0 until 20) folders["d$d"] = Folder(List(250) { FileEntry("d$d/file$it.ts", isFolder = false) }, reading = false)
    row("files-8 tree rows, 5,000 files open") { treeRows(folders, folders.keys).size.toLong() }
    val answer = List(1_000) { FileEntry("src/File${(it * 7919) % 1_000}.ts", isFolder = it % 9 == 0) }
    row("files-9 a folder of 1,000 sorted") { answer.sortedWith(FILE_ORDER).size.toLong() }
  }

  private fun firstColors(text: String): Long = runBlocking {
    var runs = 0L
    try {
      SourceColors.scan("a.ts", text) {
        runs = it.count.toLong()
        throw CancellationException()
      }
    } catch (enough: CancellationException) {
      return@runBlocking runs
    }
    runs
  }
}
