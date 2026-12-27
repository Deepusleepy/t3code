package dev.deepu.fast.core.engine

import dev.deepu.fast.core.ThreadId
import dev.deepu.fast.core.fakehost.HostStream
import dev.deepu.fast.core.fakehost.HostWire
import dev.deepu.fast.core.net.long
import dev.deepu.fast.core.net.obj
import dev.deepu.fast.core.persist.CountingDriver
import dev.deepu.fast.core.testing.Golden
import java.io.File
import java.nio.file.Files
import java.util.concurrent.Callable
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.time.Duration.Companion.minutes
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/**
 * What a tap on any thread of a busy list costs, on a virtual clock: 40 active threads, agents at work
 * in the five most recent, and a host that reads four threads side by side, as its reader pool does,
 * or one at a time, as when all of them wait for the same thing. It leaves out the phone's own work. Run with `:core:timedBench --tests '*OpenBenchTest'`.
 */
@kotlin.OptIn(ExperimentalCoroutinesApi::class)
class OpenBenchTest {
  private enum class Start(val title: String) {
    Paired("just paired"),
    Returned("back after 5 min"),
    Updated("back, host updated"),
  }

  private class Net(val title: String, val oneWayMs: Long)

  private class Host(val snapshotMs: Long, val readers: Int = 4, val freezesMs: Long = 0) {
    val title = "$snapshotMs" + (if (readers == 1) ", one at a time" else "") + if (freezesMs > 0) ", frozen for ${freezesMs / 1_000} s at the tap" else ""
  }

  private class Cell(val host: Host, val start: Start, val afterMs: Long, val rank: Int)

  private class Tap(val rank: Int, val contentMs: Long, val newestMs: Long, val currentMs: Long, val rowsAfterFirst: Int)

  private class AwaySnapshot(
    val dbDir: File,
    val savedAtMs: Long,
    val sequence: Long,
    val events: Map<ThreadId, List<JsonObject>>,
    val shellHappened: List<JsonObject>,
    val pendingShell: List<Pair<Long, JsonObject>>,
  )

  private data class PrefixKey(val hostIndex: Int, val start: Start, val phaseMs: Long)

  @Test fun tapsOnLan() = taps(LAN, "open-lan.txt")

  @Test fun tapsOverRelay() = taps(RELAY, "open-relay.txt")

  private fun taps(net: Net, into: String) {
    val cells = HOSTS.flatMap { host -> Start.entries.flatMap { start -> TAPS.flatMap { afterMs -> RANKS.map { rank -> Cell(host, start, afterMs, rank) } } } }
    val head = listOf("| Host | Start | Tap after | Rank | First content ms | Newest ms | Current ms | Rows that came late |", "| --- | --- | ---: | ---: | ---: | ---: | ---: | ---: |")
    val prefixKeys =
      HOSTS.indices.flatMap { hostIndex ->
        listOf(Start.Returned, Start.Updated).flatMap { start ->
          PHASES.map { phaseMs -> PrefixKey(hostIndex, start, phaseMs) }
        }
      }
    val snapshotRoot = Files.createTempDirectory("open-bench-snap").toFile()
    val snapshots = ConcurrentHashMap<PrefixKey, AwaySnapshot>()
    try {
      sideBySide(prefixKeys) { key ->
        snapshots[key] = captureAway(net, HOSTS[key.hostIndex], key.start, key.phaseMs, snapshotRoot)
        ""
      }
      val hostIndices = HOSTS.withIndex().associate { (index, host) -> host to index }
      write(into, head + sideBySide(cells) { cell ->
        val hostIndex = hostIndices.getValue(cell.host)
        val taps = PHASES.map { phase ->
          val snap = if (cell.start == Start.Paired) null else snapshots.getValue(PrefixKey(hostIndex, cell.start, phase))
          tap(net, cell.host, cell.start, cell.afterMs, cell.rank, phase, snap)
        }
        fun spread(of: (Tap) -> Long) = taps.map(of).sorted().let { if (it.first() == it.last()) "${it[it.size / 2]}" else "${it[it.size / 2]} (${it.last()})" }
        "| ${cell.host.title} | ${cell.start.title} | ${cell.afterMs / 1_000} s | ${cell.rank} | ${spread(Tap::contentMs)} | ${spread(Tap::newestMs)} | ${spread(Tap::currentMs)} | ${spread { it.rowsAfterFirst.toLong() }} |"
      })
    } finally {
      snapshotRoot.deleteRecursively()
    }
  }

  private fun <T> sideBySide(cells: List<T>, line: (T) -> String): List<String> {
    val threads = System.getProperty("fast.openBenchThreads")?.toIntOrNull()?.coerceAtLeast(1) ?: WORLDS_AT_ONCE
    val pool = Executors.newFixedThreadPool(threads)
    try {
      return cells.map { pool.submit(Callable { line(it) }) }.map { it.get() }
    } finally {
      pool.shutdownNow()
    }
  }

  private fun write(name: String, lines: List<String>) = File("build/bench").apply { mkdirs() }.resolve(name).writeText(lines.joinToString("\n", postfix = "\n"))

  /** What ten minutes with only the list on screen asks of the host and brings to the phone. */
  @Test
  fun listOnly() {
    val head = listOf("| Network | Host | Whole threads | Catch-ups | Values pushed | Reader busy s | Most streams at once |", "| --- | ---: | ---: | ---: | ---: | ---: | ---: |")
    write("open-list.txt", head + sideBySide(listOf(false, true).flatMap { metered -> HOSTS.map { metered to it } }) { (metered, host) ->
      var line = ""
      runTest(timeout = 5.minutes) {
        val world = world(LAN, host, metered)
        world.rig.start()
        world.live()
        var most = 0
        repeat(6_000) {
          world.rig.pass(100)
          most = maxOf(most, world.streams)
        }
        line = "| ${if (metered) "metered" else "Wi-Fi"} | ${host.title} | ${world.wholes} | ${world.catchUps} | ${world.pushed} | ${world.busyMs / 1_000} | $most |"
        world.end()
      }
      line
    })
  }

  /** How the host's work is spread after an update, when every stored copy has to be proven again. */
  @Test
  fun afterAnUpdate() {
    val head = listOf("| Host | Whole threads after 1 s | 10 s | 60 s | 5 min |", "| ---: | ---: | ---: | ---: | ---: |")
    write("open-update.txt", head + sideBySide(HOSTS) { host ->
      var line = ""
      runTest(timeout = 5.minutes) {
        val world = world(LAN, host, metered = false)
        away(world, Start.Updated)
        val before = world.wholes
        val counts = listOf(1_000L, 9_000L, 50_000L, 240_000L).map { ms ->
          world.rig.pass(ms)
          world.wholes - before
        }
        line = "| ${host.title} | ${counts.joinToString(" | ")} |"
        world.end()
      }
      line
    })
  }

  private fun captureAway(net: Net, host: Host, start: Start, phaseMs: Long, snapshotRoot: File): AwaySnapshot {
    lateinit var snapshot: AwaySnapshot
    runTest(timeout = 5.minutes) {
      val world = world(net, host, metered = false, phaseMs)
      val rig = world.rig
      rig.start()
      world.live()
      for (each in if (start == Start.Updated) world.ids.indices.map { it + 1 } else RANKS) {
        val lease = rig.engine.lease(world.ids[each - 1])
        world.until { lease.view.value.freshness == Freshness.Current }
        lease.release()
      }
      rig.background()
      rig.pass(20_000)
      rig.engine.close()
      rig.storage.close()
      rig.pass(300_000)
      val dbDir = Files.createTempDirectory(snapshotRoot.toPath(), "snap").toFile()
      for (file in rig.temp.dir.listFiles().orEmpty()) {
        if (file.isFile) file.copyTo(File(dbDir, file.name))
      }
      snapshot = world.captureSnapshot(dbDir)
      rig.temp.dir.deleteRecursively()
    }
    return snapshot
  }

  private fun tap(net: Net, host: Host, start: Start, afterMs: Long, rank: Int, phaseMs: Long, snapshot: AwaySnapshot? = null): Tap {
    var told: Tap? = null
    runTest {
      val world = world(net, host, metered = false, phaseMs, snapshot)
      val rig = world.rig
      if (snapshot != null) {
        world.quietly(10, events = 200)
        world.quietly(30, events = 40)
        if (start == Start.Updated) rig.build = "0.9.1"
        rig.start()
        rig.foreground()
        world.live()
      } else {
        away(world, start)
      }
      val scrolls = rank > ON_SCREEN - 2
      if (scrolls) {
        rig.pass(afterMs - SCROLL_MS)
        repeat((SCROLL_MS - SETTLE_MS).toInt() / FRAME_MS) {
          world.touch()
          rig.pass(FRAME_MS.toLong())
        }
        rig.pass(SETTLE_MS)
      } else {
        rig.pass(afterMs)
      }
      val id = world.ids[rank - 1]
      world.freeze()
      world.touch()
      rig.engine.prefetch(id)
      rig.pass(PRESSED_MS)
      val lease = rig.engine.lease(id)
      rig.pass(LIFTED_MS - PRESSED_MS)
      val target = world.newest(id)
      val contentMs = world.until { lease.model.value.rows.isNotEmpty() }
      val first = lease.model.value.rows.map { it.key }
      val newestMs = contentMs + world.until { (lease.view.value.state?.cursor?.value ?: 0) >= target }
      val then = lease.model.value.rows.map { it.key }
      val currentMs = newestMs + world.until { lease.view.value.freshness == Freshness.Current }
      told = Tap(rank, contentMs, newestMs, currentMs, then.size - 1 - then.indexOf(first.last()))
      world.end()
    }
    return checkNotNull(told)
  }

  /** Leaves the list live after [start]. */
  private suspend fun away(world: World, start: Start) {
    val rig = world.rig
    if (start != Start.Paired) {
      rig.start()
      world.live()
      for (each in if (start == Start.Updated) world.ids.indices.map { it + 1 } else RANKS) {
        val lease = rig.engine.lease(world.ids[each - 1])
        world.until { lease.view.value.freshness == Freshness.Current }
        lease.release()
      }
      rig.background()
      rig.pass(20_000)
      rig.engine.close()
      rig.storage.close()
      rig.pass(300_000)
      world.quietly(10, events = 200)
      world.quietly(30, events = 40)
      if (start == Start.Updated) rig.build = "0.9.1"
    }
    rig.start()
    if (start != Start.Paired) rig.foreground()
    world.live()
  }

  private suspend fun TestScope.world(net: Net, host: Host, metered: Boolean, phaseMs: Long = 0, snapshot: AwaySnapshot? = null) = World(this, net, host, metered, phaseMs, snapshot)

  private inner class World(private val test: TestScope, net: Net, private val host: Host, metered: Boolean, phaseMs: Long, snapshot: AwaySnapshot? = null) {
    val rig = EngineRig(test, driver = CountingDriver(fastSync = true))
    val ids = THREAD_IDS
    var wholes = 0
    var catchUps = 0
    var pushed = 0
    var busyMs = 0L
    private val events = ids.associateWithTo(HashMap()) { ArrayList<JsonObject>() }
    private val open = ArrayList<Pair<ThreadId, HostStream>>()
    private val queue = ArrayDeque<Read>()
    private val scheduledShell = ArrayList<Pair<Long, JsonObject>>()
    private var reading = 0
    private var frozenUntilMs = 0L
    private var sequence = LISTED_AT

    val streams: Int
      get() = open.count { it.second.open }

    init {
      rig.host.latencyMs = net.oneWayMs
      rig.host.keepsFrames = false
      rig.ahead = AheadLane({ test.testScheduler.currentTime }).also { it.metered(metered) }
      rig.host.onClientWrite = { frame -> check("thread.visit" !in frame || visits) { "marked as read with nobody looking" } }
      rig.shell.snapshot = INITIAL_SHELL_SNAPSHOT
      for (id in ids) {
        val template = TEMPLATES.getValue(id)
        rig.thread(id, template.snapshot, template.before).answerSubscribe = { stream ->
          val after = stream.request.payload.long("afterSequence")
          val missed = events.getValue(id).filter { it.long("sequence")!! > (after ?: 0) }
          val whole = after == null || missed.size > REPLAYED
          read(stream, if (whole) host.snapshotMs else RESUME_MS) {
            if (whole) wholes++ else catchUps++
            val now = events.getValue(id)
            stream.emit((if (whole) template.prefix + now else now.filter { it.long("sequence")!! > after!! }) + HostWire.threadSynchronized)
            open += id to stream
          }
          true
        }
      }
      if (snapshot != null) {
        for (file in snapshot.dbDir.listFiles().orEmpty()) {
          if (file.isFile) file.copyTo(File(rig.temp.dir, file.name), overwrite = true)
        }
        sequence = snapshot.sequence
        for ((id, saved) in snapshot.events) events.getValue(id).addAll(saved)
        rig.shell.happened.addAll(snapshot.shellHappened)
        test.testScheduler.advanceTimeBy(snapshot.savedAtMs)
        test.testScheduler.runCurrent()
        for ((fireAt, listed) in snapshot.pendingShell) {
          test.backgroundScope.launch {
            delay(fireAt - snapshot.savedAtMs)
            rig.shell.happen(listed)
          }
        }
        for (worker in 0 until WORKING) {
          val firstAt = phaseMs + worker * EVENT_MS / WORKING
          val nextAt = if (snapshot.savedAtMs < firstAt) firstAt else firstAt + ((snapshot.savedAtMs - firstAt) / EVENT_MS + 1) * EVENT_MS
          test.backgroundScope.launch {
            delay(nextAt - snapshot.savedAtMs)
            while (true) {
              happens(worker, works = true)
              delay(EVENT_MS)
            }
          }
        }
      } else {
        for (worker in 0 until WORKING) test.backgroundScope.launch {
          delay(phaseMs + worker * EVENT_MS / WORKING)
          while (true) {
            happens(worker, works = true)
            delay(EVENT_MS)
          }
        }
      }
    }

    fun captureSnapshot(dbDir: File): AwaySnapshot {
      val now = test.testScheduler.currentTime
      return AwaySnapshot(
        dbDir = dbDir,
        savedAtMs = now,
        sequence = sequence,
        events = events.mapValues { (_, list) -> list.toList() },
        shellHappened = rig.shell.happened.toList(),
        pendingShell = scheduledShell.filter { it.first > now },
      )
    }

    private var visits = false

    private inner class Read(val stream: HostStream, val costMs: Long, val answer: () -> Unit)

    private fun read(stream: HostStream, costMs: Long, answer: () -> Unit) {
      queue += Read(stream, costMs, answer)
      if (reading == host.readers) return
      reading++
      test.backgroundScope.launch {
        while (true) {
          val next = queue.removeFirstOrNull() ?: break
          if (!next.stream.open) continue
          delay(next.costMs + (frozenUntilMs - test.testScheduler.currentTime).coerceAtLeast(0))
          busyMs += next.costMs
          if (next.stream.open) next.answer()
        }
        reading--
      }
    }

    fun newest(id: ThreadId): Long = events.getValue(id).lastOrNull()?.long("sequence") ?: 60

    /** Work the phone did not hear of, while it was away. */
    fun quietly(rank: Int, events: Int) = repeat(events) { happens(rank - 1, works = false) }

    private fun happens(index: Int, works: Boolean) {
      val id = ids[index]
      val made = events.getValue(id)
      val at = ++sequence
      val says = made.size % 6 == 5
      val template = TEMPLATES.getValue(id)
      val golden = if (says) template.says else template.other
      val event = golden.obj("event")!!
      val item = JsonObject(event.obj("payload")!! + mapOf("id" to JsonPrimitive("i$at"), "ordinal" to JsonPrimitive(1_000 + at)) + if (says) mapOf("messageId" to JsonPrimitive("m$at"), "text" to JsonPrimitive("Step $at")) else emptyMap())
      val value = JsonObject(golden + mapOf("sequence" to JsonPrimitive(at), "event" to JsonObject(event + mapOf("id" to JsonPrimitive("e$at"), "payload" to item))))
      made += value
      val listed = row(id, at, minute = 59, works, items = at)
      val going = open.filter { it.first == id && it.second.open }
      val fireAt = test.testScheduler.currentTime + COALESCED_MS
      scheduledShell += fireAt to listed
      test.backgroundScope.launch {
        delay(COALESCED_MS)
        rig.shell.happen(listed)
        for ((_, stream) in going) {
          pushed++
          stream.emit(value)
        }
      }
      open.removeAll { !it.second.open }
    }

    fun live() {
      until { rig.engine.shell.value.freshness == Freshness.Current }
    }

    /** How long it took from now. */
    fun until(done: () -> Boolean): Long {
      val from = test.testScheduler.currentTime
      while (!done()) {
        check(test.testScheduler.currentTime - from < 60_000) { "never came: ${rig.engine.shell.value.freshness}, ${rig.errors}, ${rig.faults.takeLast(5)}" }
        rig.pass(1)
      }
      return test.testScheduler.currentTime - from
    }

    fun freeze() {
      frozenUntilMs = test.testScheduler.currentTime + host.freezesMs
    }

    fun touch() {
      visits = true
      checkNotNull(rig.ahead).touched()
    }

    suspend fun end() {
      rig.assertQuiet()
      assertEquals(emptyList(), rig.faults.filterNot { it.second is StreamFault.BaseRefused })
      rig.engine.close()
      rig.storage.close()
      rig.temp.dir.deleteRecursively()
    }
  }

  private class ThreadTemplate(val snapshot: JsonObject, val before: List<JsonObject>, val says: JsonObject, val other: JsonObject) {
    val prefix: List<JsonObject> = listOf(snapshot) + before
  }

  private companion object {
    val LAN = Net("LAN", oneWayMs = 6)
    val RELAY = Net("relay", oneWayMs = 35)
    val HOSTS = listOf(Host(13), Host(300), Host(500), Host(1_400), Host(500, readers = 1), Host(500, freezesMs = 3_000))
    val TAPS = listOf(1_000L, 3_000L, 10_000L)
    val RANKS = listOf(1, 5, 10, 30)
    val PHASES = listOf(0L, 500L, 1_000L)
    const val WORLDS_AT_ONCE = 4
    const val THREADS = 40
    const val WORKING = 5
    const val EVENT_MS = 1_500L
    const val RESUME_MS = 9L
    const val COALESCED_MS = 50L
    const val REPLAYED = 128
    const val LISTED_AT = 100L
    const val ON_SCREEN = 9
    const val SCROLL_MS = 900L
    const val SETTLE_MS = 260L
    const val FRAME_MS = 16
    const val PRESSED_MS = 30L
    const val LIFTED_MS = 80L

    val THREAD_IDS: List<ThreadId> = List(THREADS) { ThreadId("a${it + 1}") }
    val SHELL_ROW: JsonObject = Golden.values("shell/thread-updated").first()
    val SHELL_ROW_THREAD: JsonObject = SHELL_ROW.obj("thread")!!

    fun row(id: ThreadId, at: Long, minute: Int, works: Boolean, items: Long = 0): JsonObject {
      val changed: Map<String, JsonElement> =
        mapOf(
          "id" to JsonPrimitive(id.value),
          "status" to JsonPrimitive(if (works) "running" else "idle"),
          "updatedAt" to JsonPrimitive("2026-12-15T09:${minute.toString().padStart(2, '0')}:00.000Z"),
          "itemCount" to JsonPrimitive(items),
          "settledAt" to JsonNull,
          "pendingRuntimeRequest" to JsonNull,
        )
      return JsonObject(SHELL_ROW + ("thread" to JsonObject(SHELL_ROW_THREAD + changed))).at(at)
    }

    val INITIAL_SHELL_SNAPSHOT: JsonObject = run {
      val base = Golden.values("shell/snapshot").first()
      val list = base.obj("snapshot")!!
      val rows = THREAD_IDS.mapIndexed { index, id -> row(id, LISTED_AT, minute = 59 - index, works = index < WORKING).getValue("thread") }
      JsonObject(base + ("snapshot" to JsonObject(list + mapOf("snapshotSequence" to JsonPrimitive(LISTED_AT), "threads" to JsonArray(rows)))))
    }

    val TEMPLATES: Map<ThreadId, ThreadTemplate> = run {
      val trace = Trace("lifecycle")
      val baseSnapshotText = trace.snapshot.toString()
      val baseBeforeTexts = trace.through(60).map { it.toString() }
      val saysText = trace.event(43).toString()
      val otherText = trace.event(49).toString()
      THREAD_IDS.associateWith { id ->
        val token = "\"${id.value}\""
        ThreadTemplate(
          snapshot = json(baseSnapshotText.replace("\"t1\"", token)),
          before = baseBeforeTexts.map { json(it.replace("\"t1\"", token)) },
          says = json(saysText.replace("\"t1\"", token)),
          other = json(otherText.replace("\"t1\"", token)),
        )
      }
    }
  }
}
