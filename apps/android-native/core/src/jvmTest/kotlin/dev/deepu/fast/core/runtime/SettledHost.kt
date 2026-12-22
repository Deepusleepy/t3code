package dev.deepu.fast.core.runtime

import dev.deepu.fast.core.domain.isoInstant
import dev.deepu.fast.core.fakehost.FakeHost
import dev.deepu.fast.core.fakehost.HostStream
import dev.deepu.fast.core.fakehost.HostWire
import dev.deepu.fast.core.fakehost.HostWire.flag
import dev.deepu.fast.core.fakehost.Reply
import dev.deepu.fast.core.net.HttpRequest
import dev.deepu.fast.core.net.HttpResponse
import dev.deepu.fast.core.net.HttpTransport
import dev.deepu.fast.core.net.WireListener
import dev.deepu.fast.core.net.WireSocket
import dev.deepu.fast.core.net.WireSocketFactory
import dev.deepu.fast.core.net.long
import dev.deepu.fast.core.net.obj
import dev.deepu.fast.core.net.string
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/**
 * The thread list of a host that keeps settled threads past the newest [recent] out of its snapshot,
 * as upstream's server does: pages carry rows and no counts, and a read with limit 0 carries counts and no rows.
 */
internal class SettledHost(private val host: FakeHost, private val recent: Int = 5, private val omits: Boolean = true, private val prefix: String = "s") {
  private val threads = LinkedHashMap<String, JsonObject>()
  private val log = ArrayList<Pair<Long, JsonObject>>()
  private val streams = ArrayList<HostStream>()
  private var sequence = 1L

  /** A stream that reattaches gets a new snapshot instead of the changes it missed. */
  var forgetsHistory = false
  var failing: (limit: Int) -> Boolean = { false }

  /** Replies about older threads say what the host knew when asked, and arrive [SLOW_MS] later. */
  var slow = false

  val pageReads: Int
    get() = host.requestsFor(OLDER).count { it.payload.long("limit") != 0L }

  val countReads: Int
    get() = host.requestsFor(OLDER).count { it.payload.long("limit") == 0L }

  init {
    host.onStream("orchestration.subscribeShell", ::subscribe)
    host.onCall(OLDER) { request -> older(request.payload) }
    host.faults.delay(SLOW_MS) { frame -> slow && frame.requestId in host.requestsFor(OLDER).map { it.id } }
  }

  /** Settled threads named by how many minutes ago each settled. */
  fun settle(minutes: IntRange) = minutes.forEach { threads["$prefix-$it"] = row("$prefix-$it", it) }

  fun row(id: String, settledMinutesAgo: Int?, vararg fields: Pair<String, JsonElement>): JsonObject {
    val at = JsonPrimitive(isoInstant(NOW - (settledMinutesAgo ?: 0) * MINUTE))
    val settledAt = if (settledMinutesAgo == null) JsonNull else at
    return JsonObject(
      mapOf(
        "id" to JsonPrimitive(id),
        "projectId" to JsonPrimitive("p1"),
        "title" to JsonPrimitive(id),
        "providerInstanceId" to JsonPrimitive("codex"),
        "modelSelection" to JsonObject(mapOf("instanceId" to JsonPrimitive("codex"), "model" to JsonPrimitive("gpt-5"))),
        "runtimeMode" to JsonPrimitive("full-access"),
        "interactionMode" to JsonPrimitive("default"),
        "branch" to JsonNull,
        "worktreePath" to JsonNull,
        "lineage" to JsonObject(mapOf("parentThreadId" to JsonNull, "relationshipToParent" to JsonNull, "rootThreadId" to JsonPrimitive(id))),
        "creationSource" to JsonPrimitive("web"),
        "latestRunId" to JsonNull,
        "activeRunId" to JsonNull,
        "status" to JsonPrimitive("idle"),
        "pendingRuntimeRequest" to JsonNull,
        "latestVisibleMessage" to JsonNull,
        "latestUserMessageAt" to JsonNull,
        "itemCount" to JsonPrimitive(2),
        "createdAt" to JsonPrimitive(isoInstant(NOW - CREATED_MINUTES_AGO * MINUTE)),
        "updatedAt" to at,
        "archivedAt" to JsonNull,
        "settledAt" to settledAt,
        "settledOverride" to if (settledMinutesAgo == null) JsonNull else JsonPrimitive("settled"),
        "deletedAt" to JsonNull,
      ) + fields
    )
  }

  /** Changes one thread and tells every open stream. */
  fun put(row: JsonObject) {
    val id = row.string("id")!!
    val archived = row["archivedAt"] != null && row["archivedAt"] != JsonNull
    if (archived) threads.remove(id) else threads[id] = row
    say("kind" to JsonPrimitive("thread.updated"), "location" to JsonPrimitive(if (archived) "archive" else "active"), "thread" to row)
  }

  fun remove(id: String) {
    threads.remove(id)
    say("kind" to JsonPrimitive("thread.removed"), "location" to JsonPrimitive("active"), "threadId" to JsonPrimitive(id))
  }

  /** Sends every open stream a new snapshot. */
  fun snapshotAgain() = open().forEach { it.emit(snapshot()) }

  private fun open(): List<HostStream> = streams.filter { it.open }

  private fun say(vararg event: Pair<String, JsonElement>) {
    val value = JsonObject(mapOf(*event) + ("sequence" to JsonPrimitive(++sequence)))
    log += sequence to value
    open().forEach { it.emit(value) }
  }

  private fun subscribe(stream: HostStream) {
    streams += stream
    val after = stream.request.payload.long("afterSequence")
    val values = if (after == null || forgetsHistory) listOf(snapshot(stream.request.payload.flag("omitOlderSettled"))) else log.filter { it.first > after }.map { it.second }
    if (values.isNotEmpty()) stream.emit(values)
    stream.emit(HostWire.shellSynchronized(sequence))
  }

  private fun settled(): List<JsonObject> = threads.values.filter { it["settledAt"] != JsonNull }.sortedByDescending { it.string("settledAt")!! }

  private fun snapshot(asked: Boolean = true): JsonObject {
    val settled = settled()
    val cut = if (omits && asked) (settled.getOrNull(recent - 1) ?: settled.lastOrNull())?.string("settledAt") ?: isoInstant(NOW) else null
    val parents = threads.values.map { it.obj("lineage")!! }.filter { it.string("relationshipToParent") == "subagent" || it.flag("sideChat") }.flatMapTo(HashSet()) { listOf(it.string("parentThreadId"), it.string("rootThreadId")) }
    val held = if (cut == null) emptySet() else settled.filter { it.string("settledAt")!! < cut && !staysInList(it) && it.string("id") !in parents }.mapTo(HashSet()) { it.string("id")!! }
    val snapshot =
      mapOf(
        "snapshotSequence" to JsonPrimitive(sequence),
        "projects" to JsonArray(listOf(PROJECT)),
        "threads" to JsonArray(threads.filterKeys { it !in held }.values.toList()),
        "archivedThreads" to JsonArray(emptyList()),
      )
    val older = if (cut == null) emptyMap() else mapOf("olderSettled" to JsonObject(mapOf("before" to JsonPrimitive(cut), "asOfSequence" to JsonPrimitive(sequence), "counts" to counts(cut))))
    return JsonObject(mapOf("kind" to JsonPrimitive("snapshot"), "snapshot" to JsonObject(snapshot + older)))
  }

  private fun staysInList(row: JsonObject): Boolean =
    row.string("pinnedAt") != null ||
      row.string("snoozedUntil").let { it != null && it > isoInstant(NOW) } ||
      row.string("status") in LIVE ||
      row.string("activityRunStatus") != null ||
      row["pendingRuntimeRequest"] != JsonNull

  private fun counts(before: String): JsonArray {
    val count = settled().count { it.string("settledAt")!! < before }
    return JsonArray(if (count == 0) emptyList() else listOf(JsonObject(mapOf("projectId" to JsonPrimitive("p1"), "count" to JsonPrimitive(count)))))
  }

  private fun older(input: JsonObject): Reply {
    val limit = input.long("limit")!!.toInt()
    if (failing(limit)) return Reply.Fail(JsonObject(mapOf("_tag" to JsonPrimitive("Error"), "message" to JsonPrimitive("temporary error"))))
    val before = input.obj("before")!!
    val at = before.string("settledAt")!!
    val id = before.string("threadId")
    val page = settled().filter { it.string("settledAt")!! < at || (id != null && it.string("settledAt") == at && it.string("id")!! > id) }.take(limit)
    return Reply.Success(
      JsonObject(
        mapOf("snapshotSequence" to JsonPrimitive(sequence), "threads" to JsonArray(page), "counts" to if (limit == 0) counts(at) else JsonArray(emptyList()))
      )
    )
  }

  companion object {
    const val NOW = 1_765_780_000_000L + 41L * 24 * 3_600_000
    const val MINUTE = 60_000L
    const val SLOW_MS = 300L
    private const val CREATED_MINUTES_AGO = 2_000L
    private val LIVE = setOf("preparing", "queued", "starting", "running", "waiting")
    private const val OLDER = "orchestration.getOlderSettledThreads"
    private val PROJECT =
      JsonObject(
        mapOf(
          "id" to JsonPrimitive("p1"),
          "title" to JsonPrimitive("Main"),
          "workspaceRoot" to JsonPrimitive("/work/p1"),
          "repositoryIdentity" to JsonNull,
          "createdAt" to JsonPrimitive(isoInstant(NOW - 900_000_000L)),
          "updatedAt" to JsonPrimitive(isoInstant(NOW - 900_000_000L)),
        )
      )
  }
}

/** Sends each request to the fake host that owns its origin. */
internal class HostRouter(private val hosts: Map<String, FakeHost>) : WireSocketFactory, HttpTransport {
  private fun hostOf(url: String): FakeHost {
    val authority = url.substringAfter("://").substringBefore('/')
    return hosts.entries.first { it.key.substringAfter("://") == authority }.value
  }

  override fun open(url: String, headers: List<Pair<String, String>>, listener: WireListener): WireSocket = hostOf(url).open(url, headers, listener)

  override suspend fun execute(request: HttpRequest): HttpResponse = hostOf(request.url).execute(request)
}
