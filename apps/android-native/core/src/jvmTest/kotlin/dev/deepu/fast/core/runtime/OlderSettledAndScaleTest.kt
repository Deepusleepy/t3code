package dev.deepu.fast.core.runtime

import dev.deepu.fast.core.EnvironmentId
import dev.deepu.fast.core.ProjectId
import dev.deepu.fast.core.ThreadId
import dev.deepu.fast.core.ThreadRef
import dev.deepu.fast.core.domain.InteractionMode
import dev.deepu.fast.core.domain.Lineage
import dev.deepu.fast.core.domain.Project
import dev.deepu.fast.core.domain.RecordMap
import dev.deepu.fast.core.domain.RunStatus
import dev.deepu.fast.core.domain.RuntimeMode
import dev.deepu.fast.core.domain.Seq
import dev.deepu.fast.core.domain.SettledOverride
import dev.deepu.fast.core.domain.ShellState
import dev.deepu.fast.core.domain.ThreadSummary
import dev.deepu.fast.core.domain.Timestamp
import dev.deepu.fast.core.domain.isoInstant
import dev.deepu.fast.core.fakehost.FakeHost
import dev.deepu.fast.core.fakehost.FakeWorld
import dev.deepu.fast.core.fakehost.HostStream
import dev.deepu.fast.core.fakehost.HostWire
import dev.deepu.fast.core.fakehost.Reply
import dev.deepu.fast.core.net.HttpResponse
import dev.deepu.fast.core.net.bool
import dev.deepu.fast.core.net.long
import dev.deepu.fast.core.net.obj
import dev.deepu.fast.core.net.string
import dev.deepu.fast.core.present.MultiHostMerger
import dev.deepu.fast.core.present.ThreadListPresenter
import dev.deepu.fast.core.present.ThreadListSection
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

@OptIn(ExperimentalCoroutinesApi::class)
class OlderSettledAndScaleTest {
  private val baseMs = 1_797_321_600_000L

  private fun settledRowJson(id: String, projectId: String, settledAtMs: Long, title: String = "Thread $id"): JsonObject {
    val iso = isoInstant(settledAtMs)
    return JsonObject(
      mapOf(
        "id" to JsonPrimitive(id),
        "projectId" to JsonPrimitive(projectId),
        "title" to JsonPrimitive(title),
        "providerInstanceId" to JsonPrimitive("codex"),
        "modelSelection" to JsonObject(mapOf("instanceId" to JsonPrimitive("codex"), "model" to JsonPrimitive("gpt-5"))),
        "runtimeMode" to JsonPrimitive("full-access"),
        "interactionMode" to JsonPrimitive("default"),
        "branch" to JsonNull,
        "worktreePath" to JsonNull,
        "lineage" to JsonObject(mapOf("parentThreadId" to JsonNull, "relationshipToParent" to JsonNull, "rootThreadId" to JsonPrimitive(id))),
        "latestRunId" to JsonNull,
        "activeRunId" to JsonNull,
        "status" to JsonPrimitive("idle"),
        "pendingRuntimeRequest" to JsonNull,
        "latestVisibleMessage" to JsonNull,
        "latestUserMessageAt" to JsonNull,
        "itemCount" to JsonPrimitive(2),
        "createdAt" to JsonPrimitive(iso),
        "updatedAt" to JsonPrimitive(iso),
        "archivedAt" to JsonNull,
        "settledAt" to JsonPrimitive(iso),
        "settledOverride" to JsonPrimitive("settled"),
        "deletedAt" to JsonNull,
      )
    )
  }

  private fun activeRowJson(id: String, projectId: String, createdAtMs: Long, title: String = "Active $id"): JsonObject {
    val iso = isoInstant(createdAtMs)
    return JsonObject(
      mapOf(
        "id" to JsonPrimitive(id),
        "projectId" to JsonPrimitive(projectId),
        "title" to JsonPrimitive(title),
        "providerInstanceId" to JsonPrimitive("codex"),
        "modelSelection" to JsonObject(mapOf("instanceId" to JsonPrimitive("codex"), "model" to JsonPrimitive("gpt-5"))),
        "runtimeMode" to JsonPrimitive("full-access"),
        "interactionMode" to JsonPrimitive("default"),
        "branch" to JsonNull,
        "worktreePath" to JsonNull,
        "lineage" to JsonObject(mapOf("parentThreadId" to JsonNull, "relationshipToParent" to JsonNull, "rootThreadId" to JsonPrimitive(id))),
        "latestRunId" to JsonNull,
        "activeRunId" to JsonNull,
        "status" to JsonPrimitive("idle"),
        "pendingRuntimeRequest" to JsonNull,
        "latestVisibleMessage" to JsonNull,
        "latestUserMessageAt" to JsonNull,
        "itemCount" to JsonPrimitive(1),
        "createdAt" to JsonPrimitive(iso),
        "updatedAt" to JsonPrimitive(iso),
        "archivedAt" to JsonNull,
        "settledAt" to JsonNull,
        "settledOverride" to JsonNull,
        "deletedAt" to JsonNull,
      )
    )
  }

  private fun projectJson(id: String, title: String): JsonObject =
    JsonObject(
      mapOf(
        "id" to JsonPrimitive(id),
        "title" to JsonPrimitive(title),
        "workspaceRoot" to JsonPrimitive("/work/$id"),
        "repositoryIdentity" to JsonNull,
        "createdAt" to JsonPrimitive(isoInstant(baseMs - 900_000_000L)),
        "updatedAt" to JsonPrimitive(isoInstant(baseMs - 900_000_000L)),
      )
    )

  @Test
  fun olderSettledOmissionPaginationCountRefreshCollapseRetryAndInvalidationWorkEndToEnd() = runTest {
    val rig = CoreRig(this)
    val recentSettled = (1..5).map { i -> settledRowJson("s-$i", "p1", baseMs - i * 60_000L) }
    val olderSettled = (6..65).map { i -> settledRowJson("s-$i", "p1", baseMs - i * 60_000L) }.toMutableList()
    val cutIso = isoInstant(baseMs - 5 * 60_000L)
    var seq = 10L
    val shellStream = AtomicReference<HostStream?>(null)
    val pageCalls = AtomicInteger(0)
    val countCalls = AtomicInteger(0)
    val failNextPage = AtomicBoolean(false)
    val sawOmitFlag = AtomicBoolean(false)

    rig.host.onStream("orchestration.subscribeShell") { stream ->
      sawOmitFlag.set(stream.request.payload.bool("omitOlderSettled") == true)
      shellStream.set(stream)
      val snap =
        JsonObject(
          mapOf(
            "kind" to JsonPrimitive("snapshot"),
            "snapshot" to
              JsonObject(
                mapOf(
                  "snapshotSequence" to JsonPrimitive(seq),
                  "projects" to JsonArray(listOf(projectJson("p1", "Main"))),
                  "threads" to JsonArray(listOf(activeRowJson("a-1", "p1", baseMs + 60_000L)) + recentSettled),
                  "archivedThreads" to JsonArray(emptyList()),
                  "olderSettled" to
                    JsonObject(
                      mapOf(
                        "before" to JsonPrimitive(cutIso),
                        "asOfSequence" to JsonPrimitive(seq),
                        "counts" to JsonArray(listOf(JsonObject(mapOf("projectId" to JsonPrimitive("p1"), "count" to JsonPrimitive(olderSettled.size))))),
                      )
                    ),
                )
              ),
          )
        )
      stream.emit(listOf(snap, HostWire.shellSynchronized(seq)))
    }
    rig.host.onCall("orchestration.getOlderSettledThreads") { req ->
      val limit = req.payload.long("limit")?.toInt() ?: 25
      if (limit == 0) {
        countCalls.incrementAndGet()
        Reply.Success(
          JsonObject(
            mapOf(
              "snapshotSequence" to JsonPrimitive(seq),
              "threads" to JsonArray(emptyList()),
              "counts" to JsonArray(listOf(JsonObject(mapOf("projectId" to JsonPrimitive("p1"), "count" to JsonPrimitive(olderSettled.size))))),
            )
          )
        )
      } else {
        pageCalls.incrementAndGet()
        if (failNextPage.compareAndSet(true, false)) {
          Reply.Fail(JsonObject(mapOf("_tag" to JsonPrimitive("Error"), "message" to JsonPrimitive("temporary error"))))
        } else {
          val before = req.payload.obj("before")
          val beforeAt = before?.string("settledAt") ?: cutIso
          val beforeId = before?.string("threadId")
          val slice =
            olderSettled
              .filter { row ->
                val sa = row.string("settledAt")!!
                val id = row.string("id")!!
                sa < beforeAt || (beforeId != null && sa == beforeAt && id > beforeId)
              }
              .take(limit)
          Reply.Success(
            JsonObject(
              mapOf(
                "snapshotSequence" to JsonPrimitive(seq),
                "threads" to JsonArray(slice),
                "counts" to JsonArray(listOf(JsonObject(mapOf("projectId" to JsonPrimitive("p1"), "count" to JsonPrimitive(olderSettled.size))))),
              )
            )
          )
        }
      }
    }

    rig.start()
    rig.pair()
    val collector = backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { rig.core.threads.collect {} }
    rig.pass(200)

    assertTrue(sawOmitFlag.get(), "client must request omitOlderSettled")
    assertEquals(0, pageCalls.get(), "collapsed shelf must fetch zero older settled pages")
    assertEquals(0, countCalls.get(), "fresh snapshot needs zero count refresh")
    assertEquals(5, rig.core.threads.value.section(ThreadListSection.Settled).size)
    assertEquals(60, rig.core.threads.value.olderSettled.unloadedCount)

    seq++
    shellStream.get()!!.emit(
      listOf(
        JsonObject(
          mapOf(
            "kind" to JsonPrimitive("thread.updated"),
            "sequence" to JsonPrimitive(seq),
            "location" to JsonPrimitive("active"),
            "thread" to activeRowJson("a-1", "p1", baseMs + 60_000L, title = "Renamed active"),
          )
        )
      )
    )
    rig.pass(700)
    assertEquals(0, countCalls.get(), "active thread edit after cut must not trigger count refresh")

    rig.core.settledDemand(10)
    rig.pass(200)
    assertEquals(1, pageCalls.get())
    assertEquals(30, rig.core.threads.value.section(ThreadListSection.Settled).size)
    assertEquals(35, rig.core.threads.value.olderSettled.unloadedCount)

    seq++
    shellStream.get()!!.emit(
      listOf(
        JsonObject(
          mapOf(
            "kind" to JsonPrimitive("thread.updated"),
            "sequence" to JsonPrimitive(seq),
            "location" to JsonPrimitive("active"),
            "thread" to settledRowJson("s-6", "p1", baseMs - 6 * 60_000L, title = "Live title wins"),
          )
        )
      )
    )
    rig.pass(100)
    assertEquals("Live title wins", rig.core.threads.value.section(ThreadListSection.Settled).first { it.ref.threadId.value == "s-6" }.title)

    failNextPage.set(true)
    rig.core.settledDemand(40)
    rig.pass(200)
    assertTrue(rig.core.threads.value.olderSettled.failed)
    assertEquals(30, rig.core.threads.value.section(ThreadListSection.Settled).size)

    rig.core.retryOlderSettled()
    rig.pass(200)
    assertFalse(rig.core.threads.value.olderSettled.failed)
    assertEquals(55, rig.core.threads.value.section(ThreadListSection.Settled).size)
    assertEquals(10, rig.core.threads.value.olderSettled.unloadedCount)

    olderSettled.removeAt(0)
    seq++
    shellStream.get()!!.emit(
      listOf(
        JsonObject(
          mapOf(
            "kind" to JsonPrimitive("thread.removed"),
            "sequence" to JsonPrimitive(seq),
            "location" to JsonPrimitive("active"),
            "threadId" to JsonPrimitive("s-6"),
          )
        )
      )
    )
    rig.pass(700)
    assertTrue(countCalls.get() >= 1, "removal should trigger debounced count refresh")
    assertEquals(54, rig.core.threads.value.section(ThreadListSection.Settled).size)
    assertEquals(10, rig.core.threads.value.olderSettled.unloadedCount)

    rig.core.settledDemand(0)
    rig.pass(100)
    assertEquals(5, rig.core.threads.value.section(ThreadListSection.Settled).size)
    assertEquals(59, rig.core.threads.value.olderSettled.unloadedCount)

    rig.core.settledDemand(10)
    rig.pass(200)
    assertEquals(30, rig.core.threads.value.section(ThreadListSection.Settled).size)
    seq++
    shellStream.get()!!.emit(
      listOf(
        JsonObject(
          mapOf(
            "kind" to JsonPrimitive("snapshot"),
            "snapshot" to
              JsonObject(
                mapOf(
                  "snapshotSequence" to JsonPrimitive(seq),
                  "projects" to JsonArray(listOf(projectJson("p1", "Main"))),
                  "threads" to JsonArray(listOf(activeRowJson("a-1", "p1", baseMs + 60_000L)) + recentSettled),
                  "archivedThreads" to JsonArray(emptyList()),
                  "olderSettled" to
                    JsonObject(
                      mapOf(
                        "before" to JsonPrimitive(cutIso),
                        "asOfSequence" to JsonPrimitive(seq),
                        "counts" to JsonArray(listOf(JsonObject(mapOf("projectId" to JsonPrimitive("p1"), "count" to JsonPrimitive(olderSettled.size))))),
                      )
                    ),
                )
              ),
          )
        )
      )
    )
    rig.pass(200)
    assertEquals(30, rig.core.threads.value.section(ThreadListSection.Settled).size)

    collector.cancel()
    rig.assertQuiet()
  }

  @Test
  fun hiddenHomeSkipsListWorkAndCatchesUpImmediatelyWhenObserved() = runTest {
    val rig = CoreRig(this)
    val streamRef = AtomicReference<HostStream?>(null)
    var seq = 1L
    rig.host.onStream("orchestration.subscribeShell") { stream ->
      streamRef.set(stream)
      val snap =
        JsonObject(
          mapOf(
            "kind" to JsonPrimitive("snapshot"),
            "snapshot" to
              JsonObject(
                mapOf(
                  "snapshotSequence" to JsonPrimitive(seq),
                  "projects" to JsonArray(listOf(projectJson("p1", "Main"))),
                  "threads" to JsonArray(listOf(activeRowJson("a-1", "p1", baseMs, title = "Initial"))),
                  "archivedThreads" to JsonArray(emptyList()),
                )
              ),
          )
        )
      stream.emit(listOf(snap, HostWire.shellSynchronized(seq)))
    }
    rig.start()
    rig.pair()
    rig.pass(100)

    val revBeforeHidden = rig.core.threads.value.revision
    for (i in 1..30) {
      seq++
      streamRef.get()!!.emit(
        listOf(
          JsonObject(
            mapOf(
              "kind" to JsonPrimitive("thread.updated"),
              "sequence" to JsonPrimitive(seq),
              "location" to JsonPrimitive("active"),
              "thread" to activeRowJson("a-1", "p1", baseMs + i * 1_000L, title = "Hidden #$i"),
            )
          )
        )
      )
    }
    rig.pass(200)

    val seen = ArrayList<String?>()
    val job = backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
      rig.core.threads.collect { seen.add(it.section(ThreadListSection.Active).firstOrNull()?.title) }
    }
    rig.pass(50)
    assertEquals(listOf<String?>("Hidden #30"), seen, "returning to Home must catch up in one shot without replaying stale frames")
    assertTrue(rig.core.threads.value.revision > revBeforeHidden)
    job.cancel()
    rig.assertQuiet()
  }

  @Test
  fun incrementalMultiHostMergeMatchesFreshSortAcrossTenHostsAndSingleRowUpdates() {
    val hostCount = 10
    val rowsPerHost = 120
    val now = baseMs
    val presenters = Array(hostCount) { h -> ThreadListPresenter(EnvironmentId("env-$h"), "Host $h") }
    val states =
      Array(hostCount) { h ->
        val p1 = Project(ProjectId("p1"), "Project $h", "/work/$h", null, Timestamp(baseMs - 10_000), Timestamp(baseMs - 10_000))
        val projects = RecordMap.empty<Project>().put("p1", p1)
        val tb = RecordMap.Builder<ThreadSummary>(rowsPerHost)
        for (i in 0 until rowsPerHost) {
          val id = "t-$h-$i"
          val settled = i >= 20
          val ts = Timestamp(baseMs - (i * 1_000L + h * 100L))
          tb.put(
            id,
            ThreadSummary(
              id = ThreadId(id),
              projectId = ProjectId("p1"),
              title = "Row $h-$i",
              providerInstanceId = "codex",
              model = "gpt-5",
              runtimeMode = RuntimeMode.FullAccess,
              interactionMode = InteractionMode.Default,
              branch = null,
              worktreePath = null,
              lineage = Lineage(null, ThreadId(id), listed = true),
              latestRunId = null,
              activeRunId = null,
              status = if (i % 7 == 0 && !settled) RunStatus.Running else RunStatus.Idle,
              blockedOnThreadWait = false,
              latestRunRequestedAt = Timestamp.None,
              latestRunStartedAt = Timestamp.None,
              latestRunCompletedAt = Timestamp.None,
              latestRunCompletedAtKnown = true,
              latestRunQuiet = false,
              activityRunStartedAt = Timestamp.None,
              lastError = null,
              lastErrorClass = null,
              pendingRequest = null,
              pendingGuestMessageCount = 0,
              preview = null,
              latestUserMessageAt = ts,
              backgroundTaskCount = 0,
              backgroundTaskNeedsUser = false,
              itemCount = 1,
              createdAt = ts,
              updatedAt = ts,
              archivedAt = Timestamp.None,
              settledAt = if (settled) ts else Timestamp.None,
              settledOverride = if (settled) SettledOverride.Settled else null,
              unsettledAt = Timestamp.None,
              snoozedUntil = Timestamp.None,
              pinnedAt = if (i == 0) ts else Timestamp.None,
              pinOrderKey = null,
              activeOrderKey = null,
              group = null,
              lastVisitedAt = Timestamp.None,
              deletedAt = Timestamp.None,
            )
          )
        }
        ShellState(projects, tb.build(), null, emptyMap(), Seq(1))
      }

    val merger = MultiHostMerger()
    val outputs = Array(hostCount) { h -> presenters[h].presentOutput(states[h], emptyList(), now) }
    var merged = merger.merge(outputs.toList())
    assertEquals(hostCount * rowsPerHost, merged.rows.size)

    val editHost = 3
    val editId = "t-3-5"
    val orig = states[editHost].threads[editId]!!
    states[editHost] = states[editHost].copy(threads = states[editHost].threads.put(editId, orig.copy(title = "Edited", status = RunStatus.Running)), cursor = Seq(2))
    outputs[editHost] = presenters[editHost].presentOutput(states[editHost], emptyList(), now)
    merged = merger.merge(outputs.toList())

    val removeHost = 7
    states[removeHost] = states[removeHost].copy(threads = states[removeHost].threads.remove("t-7-25"), cursor = Seq(2))
    outputs[removeHost] = presenters[removeHost].presentOutput(states[removeHost], emptyList(), now)
    merged = merger.merge(outputs.toList())

    val freshRows =
      (0 until hostCount)
        .flatMap { h -> ThreadListPresenter(EnvironmentId("env-$h"), "Host $h").present(states[h], emptyList(), now) }
        .sortedWith(
          compareBy<dev.deepu.fast.core.present.ThreadListRow>({ it.section.ordinal }, { it.sortKey }, { it.ref.environmentId.value })
        )
    assertEquals(freshRows, merged.rows.toList())
  }

  @Test
  fun multiHostSettledFrontierHoldsBackNewerHostsRowsBelowSlowestFrontierUnlessFailed() {
    val envA = EnvironmentId("env-a")
    val envB = EnvironmentId("env-b")
    val pA = Project(ProjectId("p1"), "A", "/work/a", null, Timestamp(baseMs - 10_000), Timestamp(baseMs - 10_000))
    val pB = Project(ProjectId("p1"), "B", "/work/b", null, Timestamp(baseMs - 10_000), Timestamp(baseMs - 10_000))
    fun settled(id: String, atMs: Long) =
      ThreadSummary(
        id = ThreadId(id),
        projectId = ProjectId("p1"),
        title = id,
        providerInstanceId = "codex",
        model = "gpt-5",
        runtimeMode = RuntimeMode.FullAccess,
        interactionMode = InteractionMode.Default,
        branch = null,
        worktreePath = null,
        lineage = Lineage(null, ThreadId(id), listed = true),
        latestRunId = null,
        activeRunId = null,
        status = RunStatus.Idle,
        blockedOnThreadWait = false,
        latestRunRequestedAt = Timestamp.None,
        latestRunStartedAt = Timestamp.None,
        latestRunCompletedAt = Timestamp.None,
        latestRunCompletedAtKnown = true,
        latestRunQuiet = false,
        activityRunStartedAt = Timestamp.None,
        lastError = null,
        lastErrorClass = null,
        pendingRequest = null,
        pendingGuestMessageCount = 0,
        preview = null,
        latestUserMessageAt = Timestamp(atMs),
        backgroundTaskCount = 0,
        backgroundTaskNeedsUser = false,
        itemCount = 1,
        createdAt = Timestamp(atMs),
        updatedAt = Timestamp(atMs),
        archivedAt = Timestamp.None,
        settledAt = Timestamp(atMs),
        settledOverride = SettledOverride.Settled,
        unsettledAt = Timestamp.None,
        snoozedUntil = Timestamp.None,
        pinnedAt = Timestamp.None,
        pinOrderKey = null,
        activeOrderKey = null,
        group = null,
        lastVisitedAt = Timestamp.None,
        deletedAt = Timestamp.None,
      )

    val stateA =
      ShellState(
        RecordMap.empty<Project>().put("p1", pA),
        RecordMap.empty<ThreadSummary>().put("a-top", settled("a-top", baseMs - 1_000)).put("a-mid", settled("a-mid", baseMs - 5_000)),
        null,
        emptyMap(),
        Seq(1),
      )
    val stateB =
      ShellState(
        RecordMap.empty<Project>().put("p1", pB),
        RecordMap.empty<ThreadSummary>().put("b-top", settled("b-top", baseMs - 2_000)),
        null,
        emptyMap(),
        Seq(1),
      )

    val presA = ThreadListPresenter(envA, "A")
    val presB = ThreadListPresenter(envB, "B")
    val merger = MultiHostMerger()

    val outA = presA.presentOutput(stateA, emptyList(), baseMs, olderBefore = Timestamp(baseMs - 6_000), olderTotalCount = 10, olderFrontier = dev.deepu.fast.core.domain.SettledCursor(Timestamp(baseMs - 6_000), null))
    val outB = presB.presentOutput(stateB, emptyList(), baseMs, olderBefore = Timestamp(baseMs - 2_000), olderTotalCount = 10, olderFrontier = dev.deepu.fast.core.domain.SettledCursor(Timestamp(baseMs - 2_000), null))
    val merged = merger.merge(listOf(outA, outB))
    assertEquals(listOf("a-top", "b-top"), merged.section(ThreadListSection.Settled).map { it.ref.threadId.value })
    assertEquals(20, merged.olderSettled.unloadedCount)

    val outBFailed = presB.presentOutput(stateB, emptyList(), baseMs, olderBefore = Timestamp(baseMs - 2_000), olderTotalCount = 10, olderFrontier = dev.deepu.fast.core.domain.SettledCursor(Timestamp(baseMs - 2_000), null), olderFailed = true)
    val mergedFailed = merger.merge(listOf(outA, outBFailed))
    assertEquals(listOf("a-top", "b-top", "a-mid"), mergedFailed.section(ThreadListSection.Settled).map { it.ref.threadId.value })
    assertTrue(mergedFailed.olderSettled.failed)
  }
}
