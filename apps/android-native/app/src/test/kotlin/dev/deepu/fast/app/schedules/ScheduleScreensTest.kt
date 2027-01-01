package dev.deepu.fast.app.schedules

import android.graphics.Bitmap
import android.graphics.Canvas
import androidx.activity.ComponentActivity
import androidx.compose.runtime.*
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import dev.deepu.fast.app.theme.FastThemeProvider
import dev.deepu.fast.core.EnvironmentId
import dev.deepu.fast.core.Owner
import dev.deepu.fast.core.ProjectId
import dev.deepu.fast.core.ThreadId
import dev.deepu.fast.core.domain.RuntimeMode
import dev.deepu.fast.core.facts.*
import dev.deepu.fast.core.schedules.*
import java.io.File
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.*
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "w360dp-h800dp-xhdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class ScheduleScreensTest {
  @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
  private val dark = mutableStateOf(false)
  private val project = ProjectId("project")
  private val facts = HostFacts(
    EnvironmentId("laptop"), "Laptop", "1",
    listOf(ProviderFacts("codex", "codex", "Codex", true, true, null,
      listOf(RuntimeMode.ApprovalRequired, RuntimeMode.Auto, RuntimeMode.FullAccess), true,
      listOf(ModelFacts("Astra", "Astra", null, null, true, false, false)))),
    LaunchDefaults("codex", "Astra", RuntimeMode.FullAccess, null),
    mapOf(project to ProjectDefaults(false, null, null, RuntimeMode.ApprovalRequired, null, null, emptyMap())),
    RuntimeMode.Auto, null, listOf(ProjectFacts(project, "Garden", "/garden")), emptyList(),
    HostAbilities(false, false, false, false, false, false), null, null, true,
  )
  private val laptop = ScheduleHost(Owner(facts.environment, 1), "Laptop", true, true, facts)
  private val desktop = laptop.copy(owner = Owner(EnvironmentId("desktop"), 2), label = "Desktop")
  private val calls = mutableListOf<Pair<String, JsonObject>>()
  private val run = """{"runId":"run","workflow":"Release","title":"Review release notes","status":"waiting","updatedAt":"2027-01-01","detail":"Waiting for approval"}"""
  private val paused = """{"runId":"paused","workflow":"Triage","title":"Sort new issues","status":"paused","updatedAt":"2027-01-02","detail":"Check repository access"}"""
  private val active = """{"runId":"active","workflow":"Tests","title":"Check the build","status":"running","updatedAt":"2027-01-03"}"""
  private val question = """{"runId":"run","name":"release","askedAt":"today","request":{"title":"Ready to publish?","choices":["Approve","Hold"]}}"""
  private var task = """{"id":"task","title":"Morning review","prompt":"Summarize open pull requests.","enabled":true,"schedule":{"type":"fixed_time","timeOfDay":"09:00","weekdays":[1,2,3,4,5]},"projectId":"project","threadId":null,"workspaceStrategy":{"type":"worktree","baseRef":"main"},"modelSelection":{"instanceId":"codex","model":"Astra"},"runtimeMode":"auto","interactionMode":"default","updatedAt":"2027-01-01","lastRunStatus":"never","runCount":0,"lastRunAt":null,"nextRunAt":"2027-01-04T09:00:00Z"}"""
  private var confirmRun = true
  private var runReply: CompletableDeferred<String>? = null
  private var history: CompletableDeferred<String>? = null
  private val mounted = mutableStateOf(true)
  private val lines = MutableStateFlow(listOf("Inspecting changes"))
  private val source = object : ScheduleSource {
    override val hosts = MutableStateFlow(listOf(laptop, desktop))
    override fun subscribe(host: ScheduleHost, method: String, input: String): Flow<String> {
      history?.let { return flow { emit(it.await()); kotlinx.coroutines.awaitCancellation() } }
      val snapshot = when {
        method == "workflows.subscribe" && host == laptop -> """{"runs":[$run,$active],"questions":[$question]}"""
        method == "workflows.subscribe" -> """{"runs":[$paused],"questions":[]}"""
        host == laptop -> """{"tasks":[$task],"timeZone":"UTC"}"""
        else -> """{"tasks":[${task.replace("Morning review","Weekly recap").replace("true","false").replace("Summarize open pull requests.","Collect the week’s highlights.")}],"timeZone":"UTC"}"""
      }
      return MutableStateFlow(snapshot)
    }

    override suspend fun request(host: ScheduleHost, method: String, input: String): String {
      val data = Json.parseToJsonElement(input).jsonObject
      calls.add(method to data)
      return when (method) {
        "workflows.get" -> {
          val record = if (data["runId"] == JsonPrimitive("paused")) paused else run
          """{"run":$record,"steps":[{"name":"Read diff","kind":"agent","status":"running","attempts":1,"threadId":"agent"}]}"""
        }
        "scheduledTasks.delete" -> input
        "scheduledTasks.upsert" -> buildJsonObject {
          put("task", buildJsonObject {
            Json.parseToJsonElement(task).jsonObject.forEach { (k,v) -> put(k,v) }
            data.forEach { (k,v) -> put(k,v) }
            if ("id" !in data) put("id", "new")
          })
        }.toString()
        "scheduledTasks.setEnabled" -> """{"task":${task.replace("true", data.getValue("enabled").toString())}}"""
        "scheduledTasks.runNow" -> {
          runReply?.let { return it.await() }
          check(confirmRun) { "No confirmation. Refresh before retrying." }
          """{"task":$task}"""
        }
        else -> "null"
      }
    }

    override fun transcript(host: ScheduleHost, thread: ThreadId) = lines
  }

  private fun capture(name: String) {
    val directory = System.getenv("SCHEDULE_SHOTS") ?: return
    compose.runOnIdle {
      val window = compose.activity.window.decorView
      val bitmap = Bitmap.createBitmap(window.width, window.height, Bitmap.Config.ARGB_8888)
      window.draw(Canvas(bitmap))
      File(directory, "$name.png").outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
      bitmap.recycle()
    }
  }

  private fun click(text: String) = compose.onNodeWithText(text).performClick()
  private fun field(label: String, value: String) =
    compose.onNodeWithContentDescription(label).performScrollTo().performTextReplacement(value)

  @Test fun filtersQuestionsLiveTranscriptAndRunActions() {
    compose.setContent {
      val scope = rememberCoroutineScope()
      val store = remember { WorkflowRunsStore(scope, source, Dispatchers.Main.immediate) }
      FastThemeProvider(dark.value) { WorkflowRunsScreen(store) }
    }
    compose.onNode(hasText("Needs you") and isSelectable()).assertIsSelected()
    compose.onNodeWithText("Check the build").assertDoesNotExist()
    compose.onNodeWithContentDescription("Filter workflows").performClick()
    compose.onNodeWithText("All kinds · 2").assertIsDisplayed()
    compose.onNodeWithText("Paused · 1").performClick()
    compose.onNodeWithText("Review release notes").assertDoesNotExist()
    compose.onNodeWithContentDescription("Filter workflows, 1 active").performClick()
    click("Reset filters")
    compose.onNode(hasText("Running") and isSelectable()).performClick()
    compose.onNodeWithText("Check the build").assertIsDisplayed()
    compose.onNodeWithText("Sort new issues").assertDoesNotExist()
    click("All")
    capture("workflows-light")
    dark.value = true
    capture("workflows-dark")
    click("Review release notes")
    compose.onNodeWithText("1 agent · 1 active").assertIsDisplayed()
    compose.onNodeWithText("Agents").assertDoesNotExist()
    click("View transcript")
    compose.onNodeWithText("Inspecting changes").assertIsDisplayed()
    lines.value = listOf("Done reading")
    compose.onNodeWithText("Done reading").assertIsDisplayed()
    compose.onAllNodesWithContentDescription("Back").onLast().performClick()
    click("Ready to publish?")
    click("Approve")
    compose.onNodeWithText("Approve").assertIsSelected()
      .assert(SemanticsMatcher.expectValue(SemanticsProperties.Role, Role.RadioButton))
    compose.onNodeWithText("Hold").assertIsNotSelected()
    field("Rationale (optional)", "Reviewed")
    click("Send answer")
    compose.runOnIdle {
      assertEquals(JsonPrimitive("Reviewed"), calls.single { it.first == "workflows.answer" }.second["reason"])
    }
    compose.onNodeWithContentDescription("Back").performClick()
    click("Sort new issues")
    click("Resume")
    click("Cancel run")
    click("Cancel run and agents")
    compose.runOnIdle {
      assertEquals(listOf("workflows.answer","workflows.resume","workflows.cancel"), calls.map { it.first }.filterNot { it == "workflows.get" })
      assertEquals(0, lines.subscriptionCount.value)
    }
  }

  private fun showTasks() {
    compose.setContent {
      val scope = rememberCoroutineScope()
      if (!mounted.value) return@setContent
      val store = remember { SchedulesStore(scope, source, Dispatchers.Main.immediate) }
      FastThemeProvider(dark.value) { ScheduledTasksScreen(store) }
    }
  }

  @Test fun hostPermissionsAreCappedAndUnknownDefaultsNeverGrantFullAccess() {
    val host = laptop.copy(facts = facts.copy(projectDefaults = emptyMap()))
    val model = host.defaultModel(project)
    assertEquals(RuntimeMode.Auto, host.permissions(project, model).default)
    val unknown = host.copy(facts = facts.copy(projectDefaults = emptyMap(), maxRuntime = null,
      defaults = facts.defaults.copy(runtimeMode = RuntimeMode.Unknown)))
    assertEquals(RuntimeMode.ApprovalRequired, unknown.permissions(project, model).default)
  }

  @Test fun boundTaskUsesThreadModelAndWorkspace() {
    source.hosts.value = listOf(laptop)
    task = task.replace("\"threadId\":null", "\"threadId\":\"thread\"")
    showTasks()
    click("Edit")
    compose.onNodeWithContentDescription("Base branch").assertDoesNotExist()
    compose.onNodeWithText("Model").assertDoesNotExist()
    compose.onNodeWithText("Permissions").assertDoesNotExist()
    field("Title", "Renamed")
    compose.onNodeWithText("Save changes").performScrollTo().performClick()
    compose.onNodeWithText("Renamed").assertIsDisplayed()
  }

  @Test fun runNowRequiresReconciliationAfterAnUnconfirmedRequest() {
    source.hosts.value = listOf(laptop)
    confirmRun = false
    showTasks()
    click("Run now")
    click("Run now")
    compose.onNodeWithText("Check the previous run").assertIsDisplayed()
    compose.onNodeWithContentDescription("Close").performClick()
    click("Run now")
    click("I’ve checked the run")
    compose.runOnIdle {
      assertEquals(1, calls.size)
      confirmRun = true
    }
    click("Run now")
    compose.runOnIdle { assertEquals(2, calls.count { it.first == "scheduledTasks.runNow" }) }
  }

  @Test fun malformedRunReplySurvivesReopeningAndRequiresFreshHistory() {
    source.hosts.value = listOf(laptop)
    runReply = CompletableDeferred("{}")
    showTasks()
    click("Run now")
    compose.runOnIdle { mounted.value = false }
    compose.onNodeWithText("Run now").assertDoesNotExist()
    compose.runOnIdle {
      source.hosts.value = listOf(laptop.copy(owner = laptop.owner.copy(gen = 3)))
      mounted.value = true
    }
    compose.onNodeWithText("Run now").assertIsEnabled()
    val fresh = CompletableDeferred<String>()
    history = fresh
    click("Run now")
    compose.onNodeWithText("I’ve checked the run").assertDoesNotExist()
    val updated = task.replace(""""runCount":0""", """"runCount":1""").replace("never", "succeeded")
    compose.runOnIdle { fresh.complete("""{"tasks":[$updated]}""") }
    compose.onNodeWithText("Run history has changed.", substring = true).assertIsDisplayed()
    click("I’ve checked the run")
    compose.runOnIdle { assertEquals(1, calls.size) }
  }

  @Test fun leavingDuringDispatchDoesNotAllowAnotherRunOnReturn() {
    source.hosts.value = listOf(laptop)
    runReply = CompletableDeferred()
    showTasks()
    click("Run now")
    compose.runOnIdle {
      assertEquals(1, calls.size)
      mounted.value = false
    }
    compose.onNodeWithText("Run now").assertDoesNotExist()
    compose.runOnIdle { mounted.value = true }
    click("Run now")
    compose.onNodeWithText("Check the previous run").assertIsDisplayed()
    click("I’ve checked the run")
    compose.runOnIdle { assertEquals(1, calls.size) }
  }

  @Test fun workflowCountsLatestStepPerAgentAndKeepsOneLiveBetweenPhases() {
    val workflow = WorkflowRun("run", "Release", "Publish", "running", null, "today", null, false, null, null, null)
    val first = WorkflowStep("Review", "agent", "running", 1, null, null, ThreadId("first"), null)
    val second = first.copy(thread = ThreadId("second"))
    val detail = RunDetail(workflow, listOf(first, second, first.copy(kind = "command")), null, emptyList())
    assertEquals(AgentCounts(2, 2), detail.agentCounts())
    val followUp = detail.copy(steps = detail.steps + first.copy(status = "completed"))
    assertEquals(AgentCounts(1, 2), followUp.agentCounts())
    val waiting = followUp.copy(steps = followUp.steps + second.copy(status = "completed"))
    assertEquals(AgentCounts(1, 2), waiting.agentCounts())
    for (status in listOf("paused", "waiting", "completed")) {
      assertEquals(AgentCounts(0, 2), waiting.copy(run = workflow.copy(status = status)).agentCounts())
    }
    for (marker in listOf("+", "-", "*", "1)", "12.", "> +")) {
      assertEquals("Ship it", workflowSummary("\n  $marker Ship it\nNext item"))
    }
    assertEquals("C++ support", workflowSummary("C++ support"))
  }

  @Test fun webhookHasNoManualRunAction() {
    source.hosts.value = listOf(laptop)
    task = task.replace("fixed_time", "webhook")
    showTasks()
    compose.onNodeWithText("Webhook").assertIsDisplayed()
    compose.onNodeWithText("Run now").assertDoesNotExist()
  }

  @Test fun createEditToggleRunAndConfirmDeletion() {
    showTasks()
    compose.onNodeWithText("Morning review").assertIsDisplayed()
    capture("schedules-light")
    dark.value = true
    capture("schedules-dark")
    compose.onNodeWithContentDescription("Pause Morning review").performClick()
    compose.onNodeWithContentDescription("Resume Morning review").performClick()
    compose.onAllNodesWithText("Run now")[0].performClick()
    compose.onAllNodesWithText("Edit")[0].performClick()
    field("Title", "Code review")
    field("Cron", "0 8 * * 1-5")
    compose.onNodeWithText("Save changes").performScrollTo().performClick()
    compose.onNodeWithText("Code review").assertIsDisplayed()
    compose.onAllNodesWithText("Delete")[0].performClick()
    compose.onNodeWithContentDescription("Close").performClick()
    compose.onNodeWithText("Code review").assertIsDisplayed()
    compose.onAllNodesWithText("Delete")[0].performClick()
    click("Delete task")
    compose.onNodeWithText("Code review").assertDoesNotExist()
    compose.onNodeWithContentDescription("New task").performClick()
    field("Title", "One review")
    field("Prompt", "Read the logs")
    click("Once")
    field("Run at", "2035-01-01T12:30Z")
    compose.onNodeWithText("Ask first").performScrollTo().performClick()
    compose.onNodeWithText("Full access").assertDoesNotExist()
    compose.onNodeWithText("Accept edits").assertDoesNotExist()
    click("Auto")
    field("Base branch", "release")
    compose.onNodeWithText("Create task").performScrollTo().performClick()
    compose.onNodeWithText("One review").assertIsDisplayed()
    compose.runOnIdle {
      assertEquals(listOf("setEnabled","setEnabled","runNow","upsert","delete","upsert"), calls.map { it.first.substringAfter('.') })
      assertEquals(JsonPrimitive("auto"), calls.last().second["runtimeMode"])
      assertEquals(JsonPrimitive("once"), calls.last().second.getValue("schedule").jsonObject["type"])
      assertEquals(JsonPrimitive("release"), calls.last().second.getValue("workspaceStrategy").jsonObject["baseRef"])
    }
  }
}
