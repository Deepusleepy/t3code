package dev.deepu.fast.core.schedules

import dev.deepu.fast.core.EnvironmentId
import dev.deepu.fast.core.Owner
import dev.deepu.fast.core.ProjectId
import dev.deepu.fast.core.ThreadId
import dev.deepu.fast.core.domain.ModelSelection
import kotlin.test.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.test.*
import kotlinx.serialization.json.*

@OptIn(ExperimentalCoroutinesApi::class)
class ScheduleStoresTest {
  private val first = ScheduleHost(Owner(EnvironmentId("a"), 1), "Laptop", true, true)
  private val other = ScheduleHost(Owner(EnvironmentId("b"), 2), "Desktop", true, true)
  private val run = """{"runId":"r","workflow":"review","title":"Review","status":"waiting","updatedAt":"2027-01-01T00:00:00Z"}"""
  private val ask = """{"runId":"r","name":"ship","askedAt":"today","request":{"title":"Ready?","choices":["Yes","No"],"choiceDetails":[{"value":"No","requireReason":true}]}}"""
  private val task = """{"id":"t","title":"Daily","prompt":"Review","enabled":true,"projectId":"p","threadId":"thread","runtimeMode":"auto","interactionMode":"default","updatedAt":"2027-02-01T00:00:00Z","lastRunStatus":"never","workspaceStrategy":{"type":"worktree","baseRef":"main","startFromOrigin":true},"modelSelection":{"instanceId":"codex","model":"test","options":{"fast":false}},"schedule":{"type":"interval","everyMs":60000}}"""
  private val detail = """{"run":$run,"steps":[{"kind":"agent","name":"check","attempts":2,"status":"running","environmentId":"b","threadId":"link"}],"references":[]}"""

  private inner class Source : ScheduleSource {
    override val hosts = MutableStateFlow(listOf(first, other))
    val events = mapOf(first.owner to MutableSharedFlow<String>(1), other.owner to MutableSharedFlow<String>(1))
    val lines = MutableSharedFlow<List<String>>(1)
    val requests = mutableListOf<Triple<Owner, String, JsonObject>>()
    var response = detail
    var runReply = { """{"task":${task.replace(""""lastRunStatus":"never"""", """"lastRunStatus":"succeeded","runCount":1""")}}""" }
    var fail = false
    var block: CompletableDeferred<Unit>? = null
    var cancelled = false
    override fun subscribe(host: ScheduleHost, method: String, input: String) = flow {
      if (fail) error("offline")
      if (method == "workflows.subscribe") check(input == """{"changes":true}""")
      else check(method == "scheduledTasks.subscribe" && input == "{}")
      emitAll(events.getValue(host.owner))
    }

    override suspend fun request(host: ScheduleHost, method: String, input: String): String {
      val data = Json.parseToJsonElement(input).jsonObject
      requests.add(Triple(host.owner, method, data))
      try {
        block?.await()
      } finally {
        if (!currentCoroutineContext().isActive) cancelled = true
      }
      return when (method) {
        "workflows.get" -> response
        "scheduledTasks.delete" -> """{"id":"t"}"""
        "scheduledTasks.setEnabled" -> """{"task":${task.replace("true", data.getValue("enabled").toString())}}"""
        "scheduledTasks.runNow" -> runReply()
        "scheduledTasks.upsert" -> """{"task":$task}"""
        else -> "null"
      }
    }

    override fun transcript(host: ScheduleHost, thread: ThreadId): Flow<List<String>> {
      check(host == other && thread.value == "link")
      return lines
    }
  }

  @Test fun selectedActiveRunRefreshesEvenWhenABatchOnlyNamesAnotherRun() = runTest {
    val source = Source()
    val store = WorkflowRunsStore(backgroundScope, source, StandardTestDispatcher(testScheduler))
    val events = source.events.getValue(first.owner)
    val otherRun = run.replace("\"r\"", "\"other\"")
    events.emit("""{"runs":[$run,$otherRun],"questions":[]}""")
    source.response = """{"run":$run,"steps":[],"questions":[$ask,$ask]}"""
    store.open()
    runCurrent()
    store.select(first.owner, "r")
    runCurrent()
    val initial = assertNotNull(store.selected.value?.detail)
    assertTrue(initial.steps.isEmpty())
    assertEquals("ship", initial.questions?.single()?.name)

    suspend fun change(runs: String) {
      events.emit("""{"_tag":"changed","runs":[$runs],"removed":[],"questions":[],"closed":[]}""")
      runCurrent()
    }
    source.response = detail
    change("")
    assertEquals("link", store.selected.value?.detail?.steps?.firstOrNull()?.thread?.value)
    source.response = detail.replace("\"running\"", "\"completed\"")
    change(otherRun.replace("waiting", "running"))
    assertEquals("completed", store.selected.value?.detail?.steps?.single()?.status)
    source.events.getValue(other.owner).emit("""{"runs":[$run],"questions":[]}""")
    runCurrent()
    assertEquals(3, source.requests.size)
    change(run)
    assertEquals(4, source.requests.size)
    store.exit()
  }

  @Test fun endedRunRefreshesOnlyWhenItsUpdatedAtChanges() = runTest {
    val source = Source()
    val store = WorkflowRunsStore(backgroundScope, source, StandardTestDispatcher(testScheduler))
    val events = source.events.getValue(first.owner)
    val ended = """{"runId":"r","workflow":"review","title":"Review","status":"completed","updatedAt":"2027-01-01T00:00:00Z","endedAt":"2027-01-01T00:00:00Z"}"""
    source.response = """{"run":$ended,"steps":[]}"""
    events.emit("""{"runs":[$ended],"questions":[]}""")
    store.open()
    runCurrent()
    store.select(first.owner, "r")
    runCurrent()
    events.emit("""{"_tag":"changed","runs":[],"removed":[],"questions":[],"closed":[]}""")
    runCurrent()
    events.emit("""{"_tag":"changed","runs":[$ended],"removed":[],"questions":[],"closed":[]}""")
    runCurrent()
    assertEquals(1, source.requests.size)
    val updated = ended.replaceFirst("00:00:00Z", "00:00:01Z")
    events.emit("""{"_tag":"changed","runs":[$updated],"removed":[],"questions":[],"closed":[]}""")
    runCurrent()
    assertEquals(2, source.requests.size)
    store.exit()
  }

  @Test fun crossHostChangesQuestionsAndLinkedTranscript() = runTest {
    val source = Source()
    val store = WorkflowRunsStore(backgroundScope, source, StandardTestDispatcher(testScheduler))
    source.events.getValue(first.owner).emit("""{"runs":[$run],"questions":[$ask]}""")
    source.events.getValue(other.owner).emit("""{"runs":[$run],"questions":[]}""")
    assertEquals(0, source.hosts.subscriptionCount.value)
    store.open()
    store.open()
    runCurrent()
    assertEquals(1, source.hosts.subscriptionCount.value)
    assertEquals(first.owner, store.state.value.rows(RunFilter.NeedsInput).single().owner)
    assertEquals(other.owner, store.state.value.rows(RunFilter.Running).single().owner)
    assertEquals(2, store.state.value.rows(RunFilter.All).size)
    store.select(first.owner, "r")
    runCurrent()
    val view = assertNotNull(store.selected.value)
    val step = assertNotNull(view.detail).steps.single()
    assertEquals(2, step.attempts)
    store.showTranscript(step)
    source.lines.emit(List(40) { "$it" })
    runCurrent()
    assertEquals("8", store.transcript.value?.lines?.first())
    source.lines.emit(listOf("live"))
    runCurrent()
    assertEquals("live", store.transcript.value?.lines?.single())
    val question = store.state.value.getValue(first.owner).data!!.questions.single()
    store.answer(view, question, question.choices.last(), " ")
    runCurrent()
    assertEquals(1, source.requests.size)
    store.answer(view, question, question.choices.last(), "  needs changes  ")
    runCurrent()
    assertEquals("live", store.transcript.value?.lines?.single())
    assertEquals(1, source.lines.subscriptionCount.value)
    assertEquals(2, source.requests.count { it.second == "workflows.get" })
    store.closeTranscript()
    runCurrent()
    assertEquals(0, source.lines.subscriptionCount.value)
    assertEquals(Json.parseToJsonElement("""{"runId":"r","name":"ship","choice":"No","reason":"needs changes"}"""),
      source.requests.single { it.second == "workflows.answer" }.third)
    source.events.getValue(first.owner).emit("""{"_tag":"changed","runs":[${run.replace("waiting","paused")}],"removed":[],"questions":[],"closed":[{"runId":"r","name":"ship"}]}""")
    runCurrent()
    assertTrue(store.state.value.getValue(first.owner).data!!.questions.isEmpty())
    assertEquals("paused", store.state.value.rows(RunFilter.NeedsInput).single().run.status)
    store.resume(store.selected.value!!)
    runCurrent()
    store.cancel(store.selected.value!!)
    runCurrent()
    assertEquals(listOf("workflows.resume", "workflows.cancel"), source.requests.filter { it.second.endsWith("resume") || it.second.endsWith("cancel") }.map {
      assertEquals(first.owner, it.first)
      assertEquals("""{"runId":"r"}""", it.third.toString())
      it.second
    })
    source.events.getValue(first.owner).emit("""{"_tag":"changed","runs":[],"removed":["r"],"questions":[],"closed":[]}""")
    runCurrent()
    assertEquals(other.owner, store.state.value.rows(RunFilter.All).single().owner)
    store.exit()
    runCurrent()
    assertNull(store.selected.value)
    assertEquals(0, source.hosts.subscriptionCount.value)
    assertTrue(source.events.values.all { it.subscriptionCount.value == 0 })
  }

  @Test fun createEditPauseResumeRunAndDeleteStayOnTheirOwner() = runTest {
    val source = Source()
    val store = SchedulesStore(backgroundScope, source, StandardTestDispatcher(testScheduler))
    source.events.values.forEach { it.emit("""{"tasks":[$task],"timeZone":"Asia/Kolkata"}""") }
    store.open()
    runCurrent()
    val owner = other.owner
    val saved = store.state.value.getValue(owner).data!!.tasks.single()
    val draft = TaskDraft("Test", "Check \"quotes\"\nnow", ProjectId("p"), ModelSelection("codex", "test"),
      Schedule.Once("2028-02-29T10:00+05:30"), "feature")
    store.save(owner, draft)
    runCurrent()
    val create = source.requests.last().third
    assertFalse("id" in create)
    assertEquals(JsonPrimitive("approval-required"), create["runtimeMode"])
    assertEquals(draft.prompt, create.getValue("prompt").jsonPrimitive.content)
    assertEquals("feature", create.getValue("workspaceStrategy").jsonObject.getValue("baseRef").jsonPrimitive.content)
    assertEquals("once", create.getValue("schedule").jsonObject.getValue("type").jsonPrimitive.content)
    store.save(owner, saved.draft.copy(schedule = parseCron("30 8 * * 1-5")!!), saved)
    runCurrent()
    val edit = source.requests.last().third
    assertEquals(JsonPrimitive(true), edit["requireExisting"])
    assertFalse("threadId" in edit || "unbindThread" in edit)
    assertEquals(Json.parseToJsonElement("""{"type":"fixed_time","timeOfDay":"08:30","weekdays":[1,2,3,4,5]}"""), edit["schedule"])
    assertEquals(JsonPrimitive(false), edit.getValue("modelSelection").jsonObject.getValue("options").jsonArray.single().jsonObject["value"])
    for (enabled in listOf(false, true)) {
      store.enabled(owner, saved.id, enabled)
      runCurrent()
      assertEquals(enabled, store.state.value.getValue(owner).data!!.tasks.single().draft.enabled)
    }
    store.runNow(owner, saved.id)
    runCurrent()
    assertEquals(1L, store.state.value.getValue(owner).data!!.tasks.single().runCount)
    store.delete(owner, saved.id)
    runCurrent()
    assertEquals(listOf("upsert","upsert","setEnabled","setEnabled","runNow","delete"),
      source.requests.map { assertEquals(owner, it.first); it.second.removePrefix("scheduledTasks.") })
    assertTrue(store.state.value.getValue(owner).data!!.tasks.isEmpty())
    assertEquals(saved, store.state.value.getValue(first.owner).data!!.tasks.single())
    store.exit()
  }

  @Test fun serverFailuresAndMalformedHistoryRequireReviewEvenWithoutAPreviousCount() = runTest {
    val source = Source()
    val owner = first.owner
    val store = SchedulesStore(backgroundScope, source, StandardTestDispatcher(testScheduler))
    val events = source.events.getValue(owner)
    val updated = task.replace(""""lastRunStatus":"never"""", """"lastRunStatus":"failed","runCount":1""")
    val invalid = updated.replace(""""runCount":1""", """"runCount":-1""")
    val failures = listOf(
      { throw RequestRefused("Could not record schedule task run.") },
      { """{"task":$task}""" },
      { """{"task":$invalid}""" },
    )
    store.open()
    for ((index, reply) in failures.withIndex()) {
      events.emit("""{"tasks":[$task]}""")
      runCurrent()
      source.runReply = reply
      assertNull(store.runNow(owner, "t"))
      runCurrent()
      assertNotNull(store.state.value.getValue(owner).actionError)
      val check = assertNotNull(store.runNow(owner, "t"))
      assertNull(check.count)
      runCurrent()
      store.acknowledge(owner, "t", check)
      assertSame(check, store.runNow(owner, "t"))
      runCurrent()
      assertEquals(index + 1, source.requests.size)
      events.emit("""{"tasks":[$updated]}""")
      runCurrent()
      store.acknowledge(owner, "t", check)
    }
    store.exit()
  }

  @Test fun refreshKeepsStaleRowsAndGrantReplacementCancelsMutation() = runTest {
    val source = Source()
    val store = SchedulesStore(backgroundScope, source, StandardTestDispatcher(testScheduler))
    source.events.values.forEach { it.emit("""{"tasks":[$task]}""") }
    store.open()
    runCurrent()
    source.fail = true
    store.refresh()
    runCurrent()
    assertTrue(store.state.value.values.all { it.problem == "offline" && it.data?.tasks?.size == 1 && !it.writable })
    source.fail = false
    store.refresh()
    runCurrent()
    source.block = CompletableDeferred()
    store.delete(first.owner, "t") { fail("Stale completion") }
    store.runNow(first.owner, "t")
    runCurrent()
    assertEquals(1, source.requests.size)
    source.hosts.value = listOf(other, first.copy(owner = first.owner.copy(gen = 3), online = false))
    runCurrent()
    assertTrue(source.cancelled)
    assertNull(store.state.value[first.owner])
    assertNull(store.state.value.values.last().data)
    store.exit()
    runCurrent()
    assertTrue(store.state.value.isEmpty())
    assertEquals(0, source.hosts.subscriptionCount.value)
  }

  @Test fun supportedTimesRoundTripWithoutChangingTheirMeaning() {
    assertNull(parseCron("*/5 * * * *"))
    assertNull(parseCron("30 12 1 * *"))
    assertNull(parseCron("30 24 * * *"))
    assertEquals("0 9 * * 0,6", parseCron("0 9 * * 6-7")?.cron)
    assertTrue(validRunAt("2028-02-29T12:00:00.123Z"))
    assertFalse(validRunAt("2027-02-29T12:00Z"))
    assertFalse(validRunAt("2027-02-21T12:00"))
    val saved = taskList("""{"tasks":[$task]}""").tasks.single()
    assertFailsWith<IllegalArgumentException> { saved.draft.copy(schedule = Schedule.Interval(59999)).upsert(saved) }
    assertEquals(Json.parseToJsonElement("""{"type":"interval","everyMs":60000}"""),
      Json.parseToJsonElement(saved.draft.upsert(saved)).jsonObject["schedule"])
  }
}
