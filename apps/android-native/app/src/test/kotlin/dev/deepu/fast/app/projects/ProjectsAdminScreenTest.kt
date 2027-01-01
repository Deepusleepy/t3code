package dev.deepu.fast.app.projects

import android.content.ClipboardManager
import android.graphics.Bitmap
import android.graphics.Canvas
import androidx.activity.ComponentActivity
import androidx.activity.ComponentDialog
import androidx.compose.runtime.*
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.platform.UriHandler
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.unit.dp
import dev.deepu.fast.app.AppRig
import dev.deepu.fast.app.theme.FastThemeProvider
import dev.deepu.fast.core.EnvironmentId
import dev.deepu.fast.core.Owner
import dev.deepu.fast.core.fakehost.Reply
import dev.deepu.fast.core.projects.*
import java.io.File
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.RuleChain
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.shadows.ShadowDialog

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "w360dp-h800dp-xhdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class ProjectsAdminScreenTest {
  private val compose = createAndroidComposeRule<ComponentActivity>()
  private val rig = AppRig(compose)
  @get:Rule val rules: RuleChain = RuleChain.outerRule(compose).around(rig)
  private var dark by mutableStateOf(false)
  private val stamp = "\"2026-12-01T08:22:00.000Z\""
  private var patch = ""
  private val creation = CompletableDeferred<Unit>()
  private val writes = mutableListOf<Owner>()

  private fun snapshot(machine: String): String {
    val archived = if (machine == "Laptop") """,{"id":"old","title":"Orchard","workspaceRoot":"/work/orchard","archivedAt":$stamp}""" else ""
    return """{"snapshotSequence":91,"projects":[{"id":"garden","title":"Garden","workspaceRoot":"/work/garden",
      "repositoryIdentity":{"canonicalKey":"team/garden"},"pinnedAt":$stamp}$archived],"threads":[]}"""
  }

  private val client = object : ProjectAdminClient {
    override val machines = MutableStateFlow(listOf("Laptop", "Studio").map {
      AdminMachine(Owner(EnvironmentId(it), 1), it, true, true, true, scratch = "/scratch")
    })
    override suspend fun request(owner: Owner, method: String, payload: String): String {
      val laptop = owner.env.value == "Laptop"
      val saved = if (laptop) "saved" else ""
      val status = if (laptop) "authenticated" else "unauthenticated"
      return when (method) {
        "orchestration.getArchivedShellSnapshot" -> snapshot(owner.env.value)
        "server.getSettings" -> """{"defaultModelSelection":{"instanceId":"codex","model":"small"},
          "defaultRuntimeMode":"approval-required","defaultThreadEnvMode":"worktree",
          "sourceControlHosts":{"github":{"signIns":{"github.com":"$saved"}}}}"""
        "server.discoverSourceControl" -> """{"sourceControlProviders":[{"label":"GitHub","kind":"github",
          "status":"available","appSignIn":true,"auth":{"status":"$status",
          "account":{"_tag":"Some","value":"garden-team"}}},{"label":"GitLab","kind":"gitlab","status":"available",
          "auth":{"status":"authenticated","accounts":[{"host":"gitlab.com","account":"team","authenticated":true}]}}]}"""
        "sourceControl.signInStart" -> """{"userCode":"ABC-123","verificationUri":"https://github.com/login/device","expiresAt":1900000000000}"""
        "sourceControl.signInWait" -> awaitCancellation()
        "sourceControl.signInCancel" -> "null"
        "server.updateSettings" -> {
          patch = payload
          val settings = Json.parseToJsonElement(request(owner, "server.getSettings", "{}")).jsonObject
          val changed = Json.parseToJsonElement(payload).jsonObject.getValue("patch").jsonObject
          JsonObject(settings + changed).toString()
        }
        "projects.createNew" -> {
          writes.add(owner)
          withContext(NonCancellable) { creation.await() }
          """{"projectId":"late","workspaceRoot":"/work/late"}"""
        }
        "projects.mutate" -> {
          writes.add(owner)
          val input = Json.parseToJsonElement(payload).jsonObject
          val row = Json.parseToJsonElement(snapshot(owner.env.value)).jsonObject.getValue("projects").jsonArray
            .first { it.jsonObject["id"] == input["projectId"] }.jsonObject.toMutableMap()
          input["title"]?.let { row["title"] = it }
          input["archived"]?.let { row["archivedAt"] = if (it.jsonPrimitive.boolean) Json.parseToJsonElement(stamp) else JsonNull }
          JsonObject(row).toString()
        }
        else -> error(method)
      }
    }
  }

  private fun show(source: Boolean = false) {
    compose.setContent {
      val scope = rememberCoroutineScope()
      val store = remember { ProjectAdminStore(scope, client, Dispatchers.Main.immediate) }
      FastThemeProvider(dark) {
        if (source) {
          CompositionLocalProvider(LocalUriHandler provides object : UriHandler {
            override fun openUri(uri: String) = error("No browser")
          }) { SourceControlScreen(store) {} }
        } else ProjectsAdminScreen(store) {}
      }
    }
  }

  private fun click(text: String) = compose.onNodeWithText(text).performClick()
  private fun sheet(text: String) = compose.onNode(hasText(text) and hasAnyAncestor(isDialog()))
  private fun capture(name: String, dialog: Boolean = false) {
    val folder = System.getenv("PROJECT_SHOTS") ?: return
    for (night in listOf(false, true)) {
      compose.runOnIdle { dark = night }
      compose.mainClock.advanceTimeBy(320)
      compose.runOnIdle {
        val view = compose.activity.window.decorView
        val bitmap = Bitmap.createBitmap(view.width, view.height, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bitmap)
        view.draw(canvas)
        if (dialog) ShadowDialog.getLatestDialog().window!!.decorView.draw(canvas)
        val suffix = if (night) "dark" else "light"
        File(folder, "$name-$suffix.png").outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
      }
    }
  }

  @Test fun firstProjectCanBeBrowsedCreatedAndClonedOnThePairedHost() {
    rig.host.latencyMs = 0
    rig.world.scopes += " source-control:write"
    rig.host.onCall("orchestration.getArchivedShellSnapshot") { Reply.Success(Json.parseToJsonElement("""{"snapshotSequence":1,"projects":[]}""")) }
    rig.host.onCall("server.getSettings") { Reply.Success(Json.parseToJsonElement("{}")) }
    rig.host.onCall("filesystem.browse") {
      val path = if (it.payload.getValue("partialPath").jsonPrimitive.content == "~/") "/work" else "/work/Garden"
      Reply.Success(Json.parseToJsonElement("""{"parentPath":"$path","entries":[{"name":"Garden","fullPath":"/work/Garden"}]}"""))
    }
    rig.host.onCall("projects.mutate") {
      Reply.Success(JsonObject(it.payload + ("id" to it.payload.getValue("projectId"))))
    }
    rig.host.onCall("projects.createNew") {
      Reply.Success(Json.parseToJsonElement("""{"projectId":"new","workspaceRoot":"/work/bloom"}"""))
    }
    rig.host.onStream("subscribeProjectClones") {
      it.emit(Json.parseToJsonElement("""[{"projectId":"tea","phase":"running"}]"""))
      it.emit(Json.parseToJsonElement("""[{"projectId":"tea","phase":"failed"}]"""))
    }
    rig.host.onCall("projectClone.start") {
      Reply.Success(Json.parseToJsonElement("""{"projectId":"tea","cwd":"/work/tea","remoteUrl":"https://gitea.com/gitea/tea","repository":null}"""))
    }
    rig.pair()
    compose.setContent {
      val scope = rememberCoroutineScope()
      val store = remember { rig.core.projectAdmin(scope) }
      FastThemeProvider(dark) { ProjectsAdminScreen(store) {} }
    }
    rig.waitFor("No projects")
    capture("empty")
    click("Add project")
    click("Local folder")
    sheet("Add folder").assertIsNotEnabled()
    sheet("Browse folders").performScrollTo().assertIsDisplayed().performSemanticsAction(androidx.compose.ui.semantics.SemanticsActions.OnClick)
    rig.waitFor { rig.shows("Garden") || rig.shows("Couldn’t open this folder", substring = true) }
    sheet("Garden").assertExists()
    click("Garden")
    rig.waitFor("/work/Garden")
    click("Use this folder")
    click("Add folder")
    rig.waitFor("Active projects")
    click("Add project")
    click("New project")
    compose.onNodeWithContentDescription("Project name").performTextInput("Bloom")
    click("Create project")
    rig.waitFor("Bloom")
    click("Add project")
    click("Clone URL")
    compose.onNodeWithContentDescription("Git repository URL").performTextInput("https://gitea.com/gitea/tea/milestone/42")
    compose.onNodeWithContentDescription("Parent folder").performTextInput("/work")
    sheet("Clone into /work/tea").assertExists()
    capture("clone", true)
    sheet("Clone repository").performScrollTo().performClick()
    rig.waitFor { rig.host.requestsFor("projectClone.start").isNotEmpty() }
    val request = rig.host.requestsFor("projectClone.start").single().payload
    assertEquals("https://gitea.com/gitea/tea", request.getValue("remoteUrl").jsonPrimitive.content)
    assertEquals("/work/tea", request.getValue("destinationPath").jsonPrimitive.content)
    rig.waitFor("Clone failed. Check the URL and host credentials, then clone again.")
    compose.onNodeWithContentDescription("Refresh").assertIsEnabled()
  }

  @Test fun cancellingCreationDoesNotCloseAReopenedSheetWhenTheHostReplies() {
    show()
    click("Add project")
    sheet("Laptop").assertIsSelected()
    click("New project")
    sheet("Project name").assertExists()
    compose.onNodeWithContentDescription("Project name").performTextInput("Late")
    click("Create project")
    sheet("Working…").assertExists()
    click("Cancel")
    click("Add project")
    click("Local folder")
    compose.onNodeWithContentDescription("Folder path").performTextInput("/work/next")
    compose.runOnIdle { creation.complete(Unit) }
    sheet("Add folder").assertIsEnabled()
    compose.onNodeWithContentDescription("Folder path").assertTextContains("/work/next")
    assertEquals(1, writes.size)
  }

  @Test fun noWritesOrBrowsingWhenTheComputerOnlyAllowsReadingProjects() {
    client.machines.value = listOf(client.machines.value.first().copy(operate = false))
    show()
    click("Add project")
    click("Local folder")
    sheet("Project management permission required").assertExists()
    compose.onNodeWithText("Browse folders").assertDoesNotExist()
    compose.onNode(hasContentDescription("Back") and hasAnyAncestor(isDialog())).performClick()
    click("Clone URL")
    sheet("Source control write permission required").assertExists()
    sheet("Clone repository").assertIsNotEnabled()
    compose.onNode(hasContentDescription("Back") and hasAnyAncestor(isDialog())).performClick()
    compose.onNode(hasContentDescription("Back") and hasAnyAncestor(isDialog())).performClick()
    compose.onNode(isDialog()).assertDoesNotExist()
    assertTrue(writes.isEmpty())
  }

  @Test fun readsPinnedAndArchivedProjectsThroughThePairedRegistry() {
    rig.host.onCall("orchestration.getArchivedShellSnapshot") { Reply.Success(Json.parseToJsonElement(snapshot("Laptop"))) }
    rig.host.onCall("server.getSettings") { Reply.Success(Json.parseToJsonElement("{}")) }
    rig.pair()
    compose.setContent {
      val scope = rememberCoroutineScope()
      val store = remember { rig.core.projectAdmin(scope) }
      FastThemeProvider { ProjectsAdminScreen(store) {} }
    }
    rig.waitFor("Orchard")
    compose.onNodeWithText("Pinned").assertExists()
  }

  @Test fun renameAcrossMachinesAndRestoreArchive() {
    show()
    compose.onNodeWithText("Garden").assertHeightIsAtLeast(48.dp)
    capture("projects")
    click("Garden")
    sheet("Unpin").assertExists()
    capture("actions", true)
    click("Rename")
    compose.onNode(hasSetTextAction()).performTextReplacement("Bloom")
    click("Save name")
    compose.onNodeWithText("Bloom").assertExists()
    click("Orchard")
    click("Unarchive")
    compose.onNodeWithText("Archived projects").assertDoesNotExist()
    click("Studio")
    click("Remove checkout")
    sheet("Delete conversations and remove").assertHeightIsAtLeast(48.dp).performClick()
    compose.onNodeWithText("Studio").assertDoesNotExist()
    click("Bloom")
    click("Remove project")
    compose.onNodeWithContentDescription("Close").performClick()
    sheet("Rename").assertExists()
    compose.onNodeWithContentDescription("Close").performClick()
    compose.onNodeWithText("Bloom").assertExists()
  }

  @Test fun removalWaitsForTheLastScratchRootWhileTheSheetIsOpen() {
    val machines = client.machines.value
    client.machines.value = listOf(machines.first(), machines.last().copy(scratch = null))
    show()
    click("Studio")
    sheet("Archive").assertExists()
    sheet("Remove checkout").assertDoesNotExist()
    compose.onNodeWithContentDescription("Close").performClick()
    click("Garden")
    sheet("Rename").assertExists()
    sheet("Remove project").assertDoesNotExist()
    compose.runOnIdle { client.machines.value = machines }
    click("Remove project")
    click("Delete conversations and remove")
    compose.runOnIdle { assertEquals(machines.map { it.owner }, writes) }
    compose.onNodeWithText("Garden").assertDoesNotExist()
  }

  @Test fun renameIncludesMachinesDiscoveredWhileEditing() {
    val machines = client.machines.value
    client.machines.value = machines.take(1)
    show()
    click("Garden")
    click("Rename")
    compose.onNode(hasSetTextAction()).performTextReplacement("Bloom")
    compose.runOnIdle { client.machines.value = machines }
    click("Save name")
    compose.runOnIdle { assertEquals(machines.map { it.owner }, writes) }
    compose.onNodeWithText("Bloom").assertExists()
  }

  @Test fun vanishedGroupDoesNotReopenWhenItReturns() {
    val machines = client.machines.value
    show()
    click("Garden")
    click("Remove project")
    compose.runOnIdle { client.machines.value = emptyList() }
    compose.onNodeWithText("No machines").assertExists()
    compose.runOnIdle { client.machines.value = machines }
    compose.onNodeWithText("Garden").assertExists()
    compose.onNode(isDialog()).assertDoesNotExist()
  }

  @Test fun nestedPanelsReturnToActions() {
    fun back() = compose.runOnIdle {
      (ShadowDialog.getLatestDialog() as ComponentDialog).onBackPressedDispatcher.onBackPressed()
    }
    show()
    click("Studio")
    click("Workspace defaults")
    back()
    click("Remove checkout")
    back()
    sheet("Remove checkout").assertExists()
    back()
    click("Garden")
    click("Rename")
    back()
    sheet("Rename").assertExists()
  }

  @Test fun projectDefaultsUseTheMachineFallbackAndSaveAnOverride() {
    show()
    click("Studio")
    click("Workspace defaults")
    sheet("From machine · None").assertExists()
    click("Permissions")
    click("Auto-accept edits")
    sheet("Save defaults").performScrollTo().performClick()
    assertTrue(patch.contains("projectSettingsOverrides"))
    assertTrue(patch.contains("auto-accept-edits"))
    assertFalse(patch.contains("fallbackModelSelection"))
  }

  @Test fun hostDefaultsAndForgeActionsAreScopedToTheSelectedMachine() {
    show(true)
    capture("source")
    compose.onAllNodesWithText("Workspace defaults")[0].performClick()
    capture("defaults", true)
    click("Fallback model")
    compose.onNodeWithContentDescription("Provider instance").performTextReplacement("codex")
    compose.onNodeWithContentDescription("Model ID").performTextReplacement("other")
    click("Use model")
    compose.onNodeWithContentDescription("After a merge").performScrollTo().performClick()
    sheet("Save defaults").performScrollTo().performClick()
    assertTrue(patch.contains("fallbackModelSelection"))
    assertTrue(patch.contains("sidebarAutoSettleOnMerge"))
    click("Disconnect")
    click("Confirm disconnect")
    assertTrue(patch.contains("\"github.com\":\"\""))
  }

  @Test fun devicePromptCanBeCancelled() {
    show(true)
    compose.onNodeWithText("Sign in").assertHeightIsAtLeast(48.dp).performClick()
    compose.onNode(hasScrollToIndexAction()).performScrollToNode(hasText("Copy code and open browser"))
    compose.onNodeWithText("ABC-123", useUnmergedTree = true).assertDoesNotExist()
    compose.onNodeWithText("Copy code and open browser").performScrollTo().performClick()
    val clipboard = compose.activity.getSystemService(ClipboardManager::class.java)!!
    assertEquals("ABC-123", clipboard.primaryClip!!.getItemAt(0).text)
    compose.onNodeWithText("Copy sign-in link").performScrollTo().performClick()
    assertEquals("https://github.com/login/device", clipboard.primaryClip!!.getItemAt(0).text)
    compose.onNodeWithText("Cancel sign-in").performScrollTo().performClick()
    compose.onNodeWithText("Copy code and open browser").assertDoesNotExist()
  }
}
