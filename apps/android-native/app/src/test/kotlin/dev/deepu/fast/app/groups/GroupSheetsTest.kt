package dev.deepu.fast.app.groups

import android.graphics.Bitmap
import android.graphics.Canvas
import androidx.activity.ComponentActivity
import androidx.activity.ComponentDialog
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.unit.dp
import dev.deepu.fast.app.AppRig
import dev.deepu.fast.app.theme.FastThemeProvider
import dev.deepu.fast.core.EnvironmentId
import dev.deepu.fast.core.Owner
import dev.deepu.fast.core.ThreadId
import dev.deepu.fast.core.ThreadRef
import dev.deepu.fast.core.groups.*
import dev.deepu.fast.core.outbox.CommandPort
import dev.deepu.fast.core.outbox.DispatchOutcome
import java.io.File
import kotlinx.coroutines.CompletableDeferred
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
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
@Config(sdk = [34], qualifiers = "w360dp-h760dp-xhdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class GroupSheetsTest {
  private val compose = createAndroidComposeRule<ComponentActivity>()
  private val rig = AppRig(compose)
  @get:Rule val rules: RuleChain = RuleChain.outerRule(compose).around(rig)
  private val release = Group("release", "Release prep")
  private val local = GroupMember(ThreadRef(EnvironmentId("A"), ThreadId("1")), "Draft release notes", "Laptop", release, Owner(EnvironmentId("A"), 1))
  private val remote = GroupMember(ThreadRef(EnvironmentId("B"), ThreadId("1")), "Verify migrations", "Build server", release, Owner(EnvironmentId("B"), 1))
  private val other = remote.copy(ref = remote.ref.copy(threadId = ThreadId("2")), title = "Update screenshots", group = Group("docs", "Documentation"))
  private val thread = local.copy(ref = local.ref.copy(threadId = ThreadId("3")), group = null)
  private val sent = mutableListOf<Pair<ThreadRef, String>>()
  private var offline = false
  private var pending: CompletableDeferred<DispatchOutcome>? = null
  private val polite = SemanticsMatcher.expectValue(SemanticsProperties.LiveRegion, LiveRegionMode.Polite)
  private val error = SemanticsMatcher.keyIsDefined(SemanticsProperties.Error)
  private val open = mutableStateOf(true)

  private fun access(ref: ThreadRef): GroupAccess {
    if (offline && ref == remote.ref) return GroupAccess.Offline
    return GroupAccess.Writable(Owner(ref.environmentId, 1), CommandPort {
      sent.add(ref to it)
      pending ?: CompletableDeferred(DispatchOutcome.Accepted())
    })
  }

  private fun show(member: GroupMember? = null, dark: Boolean = false, members: List<GroupMember> = listOf(local, remote, other)) {
    compose.setContent {
      FastThemeProvider(dark) {
        if (open.value) {
          if (member == null) ManageGroupSheet(GroupTarget(listOf(local, remote)), ::access) { open.value = false }
          else ThreadGroupSheet(member, groupTargets(members), ::access) { open.value = false }
        }
      }
    }
    compose.waitForIdle()
  }

  private fun capture(name: String) {
    val dir = System.getenv("GROUP_RENDER_DIR") ?: return
    compose.runOnIdle {
      val view = ShadowDialog.getLatestDialog().window!!.decorView
      val frame = Bitmap.createBitmap(view.width, view.height, Bitmap.Config.ARGB_8888)
      view.draw(Canvas(frame))
      File(dir).mkdirs()
      File(dir, "$name.png").outputStream().use { check(frame.compress(Bitmap.CompressFormat.PNG, 100, it)) }
      frame.recycle()
    }
  }

  private fun tap(label: String) {
    compose.onNodeWithText(label).performScrollTo().performClick()
    compose.waitForIdle()
  }

  @Test fun pairedClientSendsTheGroupCommandThroughTheSelectedHostsSession() {
    val ref = rig.pair()
    rig.waitForCore { rig.core.shell(ref.environmentId)?.value?.confirmedSession != null }
    val members = rig.core.groupMembers(ref)
    val selected = members.single { it.ref == ref }
    val resolve = rig.core.groupAccess()
    compose.setContent {
      FastThemeProvider(false) {
        if (open.value) ThreadGroupSheet(selected, groupTargets(members), resolve) { open.value = false }
      }
    }
    compose.onNodeWithContentDescription("Group name").performTextReplacement("Launch")
    tap("Create group")
    rig.waitFor { !open.value }
    assertEquals(listOf("thread.group.set"), rig.committed())
  }

  @Test fun closeHasAFullTouchTarget() {
    show(thread)
    compose.onNodeWithContentDescription("Close").assertHasClickAction().assertWidthIsAtLeast(48.dp).assertHeightIsAtLeast(48.dp).performClick()
    compose.waitForIdle()
    assertFalse(open.value)
  }

  @Test fun backDismissesWhileTheHostIsStillBusy() {
    pending = CompletableDeferred()
    show(thread)
    tap("Documentation")
    val dialog = ShadowDialog.getLatestDialog() as ComponentDialog
    compose.runOnIdle { dialog.onBackPressedDispatcher.onBackPressed() }
    compose.waitForIdle()
    assertFalse(open.value)
    assertFalse(dialog.isShowing)
    pending!!.complete(DispatchOutcome.Accepted())
  }

  @Test fun cancellingAnAnnouncedUpdateStopsQueuedWrites() {
    pending = CompletableDeferred()
    val members = List(8) { local.copy(ref = local.ref.copy(threadId = ThreadId("thread$it"))) }
    compose.setContent {
      FastThemeProvider(false) {
        if (open.value) ManageGroupSheet(GroupTarget(members), ::access) { open.value = false }
      }
    }
    tap("Dissolve group")
    tap("Confirm dissolve")
    compose.onNodeWithText("Updating group…").assert(polite)
    assertEquals(4, sent.size)
    capture("busy-light")
    compose.onNodeWithContentDescription("Close").performClick()
    compose.waitForIdle()
    assertFalse(open.value)
    pending!!.complete(DispatchOutcome.Accepted())
    compose.waitForIdle()
    assertEquals(4, sent.size)
  }

  @Test fun typedActiveNameJoinsWithItsOriginalIdAndSpelling() {
    show(thread)
    compose.onNodeWithContentDescription("Group name").performTextReplacement("  reLEASE PreP ")
    tap("Join group")
    val group = Json.parseToJsonElement(sent.single().second).jsonObject.getValue("group")
    assertEquals("""{"id":"release","name":"Release prep"}""", group.toString())
  }

  @Test fun settledNameCreatesAFreshGroup() {
    show(thread, members = listOf(local.copy(settled = true)))
    compose.onNodeWithContentDescription("Group name").performTextReplacement("Release prep")
    tap("Create group")
    val group = Json.parseToJsonElement(sent.single().second).jsonObject.getValue("group").jsonObject
    assertNotEquals(release.id, group.getValue("id").jsonPrimitive.content)
  }

  @Test fun incompleteMembershipKeepsTheSheetOpenAndExplainsHowToRetry() {
    val hosts = object : GroupHosts {
      override fun invoke(ref: ThreadRef) = access(ref)
      override fun latest(target: GroupTarget) = null
    }
    compose.setContent {
      FastThemeProvider(true) {
        if (open.value) ManageGroupSheet(GroupTarget(listOf(local)), hosts) { open.value = false }
      }
    }
    tap("Dissolve group")
    tap("Confirm dissolve")
    compose.onNodeWithText("Load older settled threads", substring = true).assert(polite).assert(error).assertIsDisplayed()
    assertTrue(open.value)
    assertTrue(sent.isEmpty())
  }

  @Test fun pairingChangeRequiresFreshDissolveConfirmationForTheWholeGroup() {
    val target = mutableStateOf(GroupTarget(listOf(local, remote)))
    var otherGeneration = 1L
    val hosts = object : GroupHosts {
      override fun invoke(ref: ThreadRef) = access(ref)
      override fun generations(target: GroupTarget) = super.generations(target) + ("C" to otherGeneration)
    }
    compose.setContent {
      FastThemeProvider(false) {
        if (open.value) ManageGroupSheet(target.value, hosts) { open.value = false }
      }
    }
    tap("Dissolve group")
    compose.onNodeWithText("Confirm dissolve").assertIsDisplayed()
    compose.runOnIdle {
      target.value = GroupTarget(listOf(local, remote.copy(owner = remote.owner.copy(gen = 2))))
    }
    compose.onNodeWithText("Confirm dissolve").assertDoesNotExist()
    tap("Dissolve group")
    compose.runOnIdle { otherGeneration++ }
    tap("Confirm dissolve")
    compose.onNodeWithText("Confirm dissolve").assertDoesNotExist()
    compose.onNodeWithText("Dissolve group").assertHasClickAction()
    assertTrue(sent.isEmpty())
  }

  @Test fun managementUsesMembersAddedWhileConfirming() {
    val target = mutableStateOf(GroupTarget(listOf(local)))
    compose.setContent {
      FastThemeProvider(false) {
        if (open.value) ManageGroupSheet(target.value, ::access) { open.value = false }
      }
    }
    tap("Dissolve group")
    compose.runOnIdle { target.value = GroupTarget(listOf(local, remote)) }
    tap("Confirm dissolve")
    assertEquals(listOf(local.ref, remote.ref), sent.map { it.first })
  }

  @Test fun createRejectsBlankAndOversizedNamesAndTrimsTheSubmittedValue() {
    show(thread)
    val field = compose.onNodeWithContentDescription("Group name")
    field.performTextReplacement("  ")
    compose.onNodeWithText("Create group").assertIsNotEnabled()
    field.performTextReplacement("a".repeat(81))
    compose.onNodeWithText("Use 80 characters or fewer").assert(polite).assert(error)
    compose.onNodeWithText("Create group").assertIsNotEnabled()
    field.performTextReplacement("  Design review  ")
    capture("create-light")
    tap("Create group")
    assertFalse(open.value)
    val json = Json.parseToJsonElement(sent.single().second).jsonObject
    assertEquals("Design review", json.getValue("group").jsonObject.getValue("name").jsonPrimitive.content)
    assertEquals("null", json.getValue("expectedGroup").toString())
  }

  @Test fun joinFromDifferentHostShowsOwnersAndOnlyWritesTheSelectedThread() {
    show(thread, dark = true)
    compose.onNodeWithText("2 threads · Laptop, Build server", useUnmergedTree = true).assertIsDisplayed()
    capture("join-dark")
    tap("Documentation")
    assertEquals(thread.ref, sent.single().first)
    assertTrue(sent.single().second.contains("\"id\":\"docs\""))
    assertFalse(open.value)
  }

  @Test fun leaveChecksCurrentMembership() {
    show(local)
    capture("leave-light")
    tap("Leave group")
    assertTrue(sent.single().second.contains("\"group\":null,\"expectedGroup\":{\"id\":\"release\""))
    assertFalse(open.value)
  }

  @Test fun renameKeepsFailedHostVisibleUntilRetryAndSkipsSuccessfulThread() {
    offline = true
    show(dark = true)
    compose.onNodeWithText("Rename group").assertIsNotEnabled()
    compose.onNodeWithContentDescription("Group name").performTextReplacement(" Launch ")
    capture("rename-dark")
    tap("Rename group")
    compose.onNodeWithText("Build server · Verify migrations").assertIsDisplayed()
    compose.onNodeWithText("Host offline").assertIsDisplayed()
    compose.onNodeWithText("Retry failed").assertHeightIsAtLeast(48.dp)
    compose.onNode(polite and error).assertIsDisplayed()
    capture("retry-dark")
    assertEquals(local.ref, sent.single().first)
    offline = false
    tap("Retry failed")
    assertFalse(open.value)
    assertEquals(listOf(local.ref, remote.ref), sent.map { it.first })
    assertTrue(sent.all { it.second.contains("\"name\":\"Launch\"") })
  }

  @Test fun dissolveCanBeCancelledThenConfirmedAndRetried() {
    show()
    tap("Dissolve group")
    capture("dissolve-light")
    tap("Cancel")
    assertTrue(sent.isEmpty())
    offline = true
    tap("Dissolve group")
    tap("Confirm dissolve")
    compose.onNodeWithText("Host offline").assertIsDisplayed()
    capture("retry-light")
    offline = false
    tap("Retry failed")
    assertFalse(open.value)
    assertEquals(listOf(local.ref, remote.ref), sent.map { it.first })
    assertTrue(sent.all { it.second.contains("\"group\":null") })
  }
}
