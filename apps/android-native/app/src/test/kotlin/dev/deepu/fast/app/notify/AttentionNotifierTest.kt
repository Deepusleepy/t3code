package dev.deepu.fast.app.notify

import android.Manifest
import android.app.Application
import android.app.Notification
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Intent
import android.os.Build
import dev.deepu.fast.app.LaunchRequest
import dev.deepu.fast.app.MainActivity
import dev.deepu.fast.core.EnvironmentId
import dev.deepu.fast.core.ProjectId
import dev.deepu.fast.core.RuntimeRequestId
import dev.deepu.fast.core.ThreadId
import dev.deepu.fast.core.ThreadRef
import dev.deepu.fast.core.domain.PendingRequest
import dev.deepu.fast.core.domain.RequestKind
import dev.deepu.fast.core.domain.Timestamp
import dev.deepu.fast.core.present.Attention
import dev.deepu.fast.core.present.RowStatus
import dev.deepu.fast.core.present.ThreadListRow
import dev.deepu.fast.core.present.ThreadListSection
import dev.deepu.fast.core.present.WaitingSignal
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class AttentionNotifierTest {
  private val app get() = RuntimeEnvironment.getApplication()
  private val manager get() = checkNotNull(app.getSystemService(NotificationManager::class.java))
  private val posted get() = manager.activeNotifications.map { it.notification }
  private val rows = MutableStateFlow(emptyList<ThreadListRow>())
  private val active = MutableStateFlow<ThreadRef?>(null)
  private val mode = MutableStateFlow(NotificationMode.All)
  private val mac = ThreadRef(EnvironmentId("mac"), ThreadId("same"))
  private val msi = ThreadRef(EnvironmentId("msi"), mac.threadId)

  private fun TestScope.start() = backgroundScope.launch {
    if (Build.VERSION.SDK_INT >= 33) shadowOf(app).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
    AttentionNotifier(app).observe(rows, active, mode)
  }

  private fun TestScope.show(vararg items: ThreadListRow) {
    rows.value = items.toList()
    runCurrent()
  }

  private fun result(ref: ThreadRef, at: Long = 1, failed: Boolean = false) = ThreadListRow(
    ref = ref,
    section = ThreadListSection.Active,
    sortKey = "",
    title = ref.threadId.value,
    projectId = ProjectId("project"),
    projectTitle = "Project",
    environmentLabel = ref.environmentId.value,
    providerInstanceId = null,
    providerLabel = null,
    status = if (failed) RowStatus.Failed else RowStatus.Done,
    statusSinceEpochMs = at,
    updatedAtEpochMs = at,
    settledAtEpochMs = null,
    snoozedUntilEpochMs = null,
    pinned = false,
    unread = true,
    errorText = null,
    groupName = null,
    previewText = null,
    attention = Attention.Result(null, Timestamp(at), failed),
  )

  private fun request(ref: ThreadRef, id: String, kind: RequestKind = RequestKind.Command) =
    WaitingSignal(ref, PendingRequest(RuntimeRequestId(id), kind, Timestamp(2)), Timestamp(2))

  private fun waiting(vararg signals: WaitingSignal) = result(mac).copy(attention = Attention.Waiting(signals.toList()))

  private fun Notification.target() = LaunchRequest.from(shadowOf(contentIntent).savedIntent, 1).thread

  @Test
  fun channelsAndPermissionAreIndependentOfSettings() = runTest {
    start()
    runCurrent()
    assertEquals(NotificationManager.IMPORTANCE_HIGH, manager.getNotificationChannel("needs_attention").importance)
    assertEquals(NotificationManager.IMPORTANCE_DEFAULT, manager.getNotificationChannel("run_finished").importance)
    shadowOf(app).denyPermissions(Manifest.permission.POST_NOTIFICATIONS)
    show(result(mac))
    assertTrue(posted.isEmpty())
    shadowOf(app).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
    show(result(mac, 2))
    assertEquals("run_finished", posted.single().channelId)
    shadowOf(manager).setNotificationsEnabled(false)
    show(result(mac, 3))
    assertTrue(posted.isEmpty())
  }

  @Test
  @Config(sdk = [30])
  fun beforeAndroid13NoRuntimeGrantIsNeeded() = runTest {
    start()
    show(result(mac, failed = true))
    assertEquals("needs_attention", posted.single().channelId)
  }

  @Test
  fun activeThreadIsSuppressedAndOpeningOrMarkingSeenCancelsOnlyThatHost() = runTest {
    active.value = mac
    start()
    show(result(mac), result(msi))
    assertEquals(msi, posted.single().target())
    active.value = null
    runCurrent()
    assertEquals(msi, posted.single().target())
    show(result(mac, 2), result(msi))
    assertEquals(setOf(mac, msi), posted.map { it.target() }.toSet())
    active.value = msi
    runCurrent()
    assertEquals(mac, posted.single().target())
    show(result(msi))
    assertTrue(posted.isEmpty())
  }

  @Test
  fun reconnectReplayAndDismissalStayQuietButNewResultsAndRequestsAlert() = runTest {
    start()
    val first = waiting(request(mac, "one"))
    show(first, result(msi))
    assertEquals(2, posted.size)
    manager.cancelAll()
    show(first.copy(updatedAtEpochMs = 10), result(msi))
    assertTrue(posted.isEmpty())
    show()
    show(first, result(msi))
    assertTrue(posted.isEmpty())
    show(waiting(request(mac, "two", RequestKind.UserInput)), result(msi, 2))
    assertEquals(setOf("needs_attention", "run_finished"), posted.map { it.channelId }.toSet())
    show()
    show(first, result(msi))
    assertTrue(posted.isEmpty())
  }

  @Test
  fun restartingTheCollectorDoesNotResurrectDismissedNotifications() = runTest {
    val job = start()
    val first = waiting(request(mac, "one"))
    show(first, result(msi))
    show(waiting(request(mac, "two")), result(msi, 2))
    assertEquals(2, posted.size)
    job.cancel()
    manager.cancelAll()
    start()
    runCurrent()
    assertTrue(posted.isEmpty())
    show(first, result(msi))
    assertTrue(posted.isEmpty())
    show(waiting(request(mac, "three")), result(msi, 3))
    assertEquals(2, posted.size)
  }

  @Test
  fun preferencePersistsAndLoweringItRemovesDisallowedAlerts() = runTest {
    val prefs = NotificationPrefs(app)
    assertEquals(NotificationMode.Off, prefs.mode.value)
    prefs.setMode(NotificationMode.All)
    assertEquals(NotificationMode.All, NotificationPrefs(app).mode.value)
    shadowOf(app).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
    backgroundScope.launch { AttentionNotifier(app).observe(rows, active, prefs.mode) }
    show(result(mac), result(msi, failed = true))
    assertEquals(2, posted.size)
    prefs.setMode(NotificationMode.NeedsAttentionOnly)
    runCurrent()
    assertEquals(msi, posted.single().target())
    show(waiting(request(mac, "approve")), result(msi, 2))
    assertEquals(mac, posted.single().target())
    prefs.setMode(NotificationMode.Off)
    runCurrent()
    assertTrue(posted.isEmpty())
    show(result(mac, 3, failed = true))
    prefs.setMode(NotificationMode.All)
    runCurrent()
    assertTrue(posted.isEmpty())
  }

  @Test
  fun childrenRouteToTheirOwnerAndMultipleRequestsUseOneSlotPerThread() = runTest {
    start()
    val child = mac.copy(threadId = ThreadId("child"))
    val first = request(child, "one")
    val second = request(child, "two", RequestKind.UserInput)
    show(waiting(first))
    assertEquals(child, posted.single().target())
    show(waiting(first, second))
    assertEquals("Question waiting", posted.single().extras.getString(Notification.EXTRA_TEXT))
    show(waiting(first, second).copy(title = "New title"))
    assertEquals(child, posted.single().target())
    active.value = child
    runCurrent()
    assertTrue(posted.isEmpty())
  }

  @Test
  fun fiveCompletionsShareOneSummaryWithoutGroupingAnotherMachine() = runTest {
    start()
    val results = List(5) { result(mac.copy(threadId = ThreadId("thread-$it"))) }
    show(*results.toTypedArray(), result(msi))
    val summary = posted.single { it.flags and Notification.FLAG_GROUP_SUMMARY != 0 }
    assertEquals(5, summary.number)
    assertEquals(results.first().ref, summary.target())
    assertEquals(6, posted.count { it.group == summary.group })
    assertEquals(msi, posted.single { it.group == null }.target())
    assertEquals(1, posted.count { it.group == summary.group && it.groupAlertBehavior == Notification.GROUP_ALERT_ALL })
    show(results.last(), result(msi))
    assertEquals(setOf(results.last().ref, msi), posted.map { it.target() }.toSet())
    assertTrue(posted.all { it.group == null })
    show()
    assertTrue(posted.isEmpty())
  }

  @Test
  fun pendingIntentTargetsTheActivityAndRoundTripsEscapedPathSegments() {
    val ref = ThreadRef(EnvironmentId("a/b"), ThreadId("t ?#%"))
    val pending = NotificationIntents.open(app, ref)
    val saved = shadowOf(pending)
    assertEquals(PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT, saved.flags)
    assertEquals(Intent.ACTION_VIEW, saved.savedIntent.action)
    assertEquals(MainActivity::class.java.name, saved.savedIntent.component?.className)
    assertEquals("deepufast://threads/a%2Fb/t%20%3F%23%25", saved.savedIntent.dataString)
    assertEquals(ref, LaunchRequest.from(saved.savedIntent, 1).thread)
    assertNotEquals(NotificationIntents.open(app, mac), NotificationIntents.open(app, msi))
  }
}
