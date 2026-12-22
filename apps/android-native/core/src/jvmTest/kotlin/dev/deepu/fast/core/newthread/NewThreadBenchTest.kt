package dev.deepu.fast.core.newthread

import dev.deepu.fast.core.EnvironmentId
import dev.deepu.fast.core.MessageId
import dev.deepu.fast.core.ProjectId
import dev.deepu.fast.core.ThreadId
import dev.deepu.fast.core.attach.HeldImages
import dev.deepu.fast.core.domain.InteractionMode
import dev.deepu.fast.core.domain.Lineage
import dev.deepu.fast.core.domain.LineageKind
import dev.deepu.fast.core.domain.Project
import dev.deepu.fast.core.domain.RecordMap
import dev.deepu.fast.core.domain.RunStatus
import dev.deepu.fast.core.domain.RuntimeMode
import dev.deepu.fast.core.domain.Seq
import dev.deepu.fast.core.domain.ShellState
import dev.deepu.fast.core.domain.ThreadSummary
import dev.deepu.fast.core.domain.Timestamp
import dev.deepu.fast.core.facts.HostFacts
import dev.deepu.fast.core.facts.facts
import dev.deepu.fast.core.lane.wire.HostConfig
import dev.deepu.fast.core.runtime.EnvironmentModel
import dev.deepu.fast.core.runtime.LinkStatus
import dev.deepu.fast.core.testing.Golden
import dev.deepu.fast.core.wire.JsonReader
import java.lang.management.ManagementFactory
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlinx.coroutines.Job
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

class NewThreadBenchTest {
  @Volatile private var sink = 0L
  private val mx = ManagementFactory.getThreadMXBean() as com.sun.management.ThreadMXBean

  private class Sample(val micros: Double, val bytes: Long)

  private inline fun samples(warmup: Int, rounds: Int, block: () -> Long): List<Sample> {
    repeat(warmup) { sink = sink xor block() }
    val id = Thread.currentThread().id
    return List(rounds) {
      val b0 = mx.getThreadAllocatedBytes(id)
      val t0 = System.nanoTime()
      sink = sink xor block()
      Sample((System.nanoTime() - t0) / 1_000.0, (mx.getThreadAllocatedBytes(id) - b0).coerceAtLeast(0L))
    }
  }

  private fun report(row: String, samples: List<Sample>) {
    val times = samples.map { it.micros }.sorted()
    val bytes = samples.map { it.bytes }.sorted()
    println("row %-50s p50 %9.1f µs  p90 %9.1f µs  alloc p50 %8.1f KB  n=%d".format(row, times[times.size / 2], times[times.size * 9 / 10], bytes[bytes.size / 2] / 1024.0, samples.size))
  }

  @Test
  fun theNewThreadScreenOnABusyHost() {
    val env = EnvironmentId("env-bench")
    val hosts = listOf(EnvironmentModel(env, "Bench", "http://bench.local:3773", LinkStatus.Online))
    val facts = busyFacts(env)
    val shell = busyShell(projects = 300, threads = 5_000)
    val main = BranchAnswer.Repository(listOf(Branch("main", isCurrent = true, isDefault = true)), hasMore = false, hasRemote = false)
    val branches = List(300) { p -> ProjectId("p$p") to ProjectRead<BranchAnswer>("/work/project-$p", visit = 0, Job(), main) }.toMap()
    val draft = Draft(null, null, null, null, null, null, null, null, "Fix the flaky test in the list", ThreadId("t-new"), "c-new", MessageId("m-new"), null)
    val first = NewThreadPresenter.present(draft, LaunchPhase.Editing, hosts, facts, ShellIndex.of(shell), HeldImages.NONE, branches = branches)
    assertEquals(301, first.projects.size)
    assertEquals(ProjectPick.Scratch, first.projects.last().pick)
    assertNotNull(first.model)
    assertEquals(emptySet(), first.blockers)
    println("row newthread-0 sizes: ${shell.projects.size} projects, ${shell.threads.size} threads, ${facts.providers.size} providers, ${facts.providers.sumOf { it.models.size }} models")
    report("newthread-1 shell index, once per shell change", samples(200, 300) { ShellIndex.of(shell).projects.size.toLong() })
    val index = ShellIndex.of(shell)
    var typed = 0
    report("newthread-2 model per keystroke, index held", samples(2_000, 2_000) { NewThreadPresenter.present(draft.copy(text = draft.text + ++typed), LaunchPhase.Editing, hosts, facts, index, HeldImages.NONE, branches = branches).projects.size.toLong() })
    report("newthread-3 first model, cold: index + model", samples(200, 300) { NewThreadPresenter.present(draft, LaunchPhase.Editing, hosts, facts, ShellIndex.of(shell), HeldImages.NONE, branches = branches).projects.size.toLong() })
  }

  private fun busyFacts(env: EnvironmentId): HostFacts {
    val base = Golden.json("plain/HostConfig")
    val template = (base["providers"] as JsonArray)[0] as JsonObject
    val model = (template["models"] as JsonArray)[0] as JsonObject
    val providers =
      List(6) { p ->
        JsonObject(
          template +
            mapOf(
              "instanceId" to JsonPrimitive("provider-$p"),
              "models" to JsonArray(List(40) { m -> JsonObject(model + mapOf("slug" to JsonPrimitive("model-$p-$m"), "name" to JsonPrimitive("Model $p $m"), "isDefault" to JsonPrimitive(m == 0))) }),
            )
        )
      }
    return HostConfig.read(JsonReader(JsonObject(base + ("providers" to JsonArray(providers))).toString())).facts(env, null, live = true)
  }

  private fun busyShell(projects: Int, threads: Int): ShellState {
    val at = { n: Long -> Timestamp(1_700_000_000_000 + n) }
    var projectMap = RecordMap.empty<Project>()
    for (p in 0 until projects) projectMap = projectMap.put("p$p", Project(ProjectId("p$p"), "Project $p", "/work/project-$p", null, at(p.toLong()), at(p.toLong())))
    var threadMap = RecordMap.empty<ThreadSummary>()
    for (t in 0 until threads) {
      val id = ThreadId("t$t")
      threadMap = threadMap.put("t$t", summary(id, ProjectId("p${(t * 7919) % projects}"), "provider-${t % 6}", "model-${t % 6}-${t % 40}", at(10_000L + (t * 104_729L) % 1_000_000L), archived = if (t % 9 == 0) at(1) else Timestamp.None))
    }
    return ShellState(projectMap, threadMap, null, emptyMap(), Seq.None)
  }

}

internal fun summary(id: ThreadId, project: ProjectId, instance: String, model: String, updated: Timestamp, archived: Timestamp, runtime: RuntimeMode = RuntimeMode.FullAccess) =
  ThreadSummary(
    id = id,
    projectId = project,
    title = "Thread ${id.value}",
    providerInstanceId = instance,
    model = model,
    runtimeMode = runtime,
    interactionMode = InteractionMode.Default,
    branch = null,
    worktreePath = null,
    lineage = Lineage(null, id, LineageKind.Listed),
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
    activityLive = null,
    lastError = null,
    lastErrorClass = null,
    pendingRequest = null,
    pendingGuestMessageCount = 0,
    preview = null,
    latestUserMessageAt = Timestamp.None,
    backgroundTaskCount = 0,
    backgroundTaskNeedsUser = false,
    itemCount = 0,
    createdAt = updated,
    updatedAt = updated,
    archivedAt = archived,
    settledAt = Timestamp.None,
    settledOverride = null,
    unsettledAt = Timestamp.None,
    snoozedUntil = Timestamp.None,
    pinnedAt = Timestamp.None,
    pinOrderKey = null,
    activeOrderKey = null,
    group = null,
    lastVisitedAt = Timestamp.None,
    deletedAt = Timestamp.None,
  )
