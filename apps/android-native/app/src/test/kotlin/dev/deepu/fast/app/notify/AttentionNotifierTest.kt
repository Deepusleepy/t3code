package dev.deepu.fast.app.notify

import android.Manifest
import android.app.Application
import android.app.Notification
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Intent
import android.os.Build
import android.service.notification.StatusBarNotification
import dev.deepu.fast.app.LaunchRequest
import dev.deepu.fast.app.MainActivity
import dev.deepu.fast.app.corePlatform
import dev.deepu.fast.app.unused
import dev.deepu.fast.core.EnvironmentId
import dev.deepu.fast.core.ProjectId
import dev.deepu.fast.core.RuntimeRequestId
import dev.deepu.fast.core.ThreadId
import dev.deepu.fast.core.ThreadRef
import dev.deepu.fast.core.domain.PendingRequest
import dev.deepu.fast.core.domain.RequestKind
import dev.deepu.fast.core.domain.Seq
import dev.deepu.fast.core.domain.ShellState
import dev.deepu.fast.core.domain.Timestamp
import dev.deepu.fast.core.engine.Freshness
import dev.deepu.fast.core.engine.ShellView
import dev.deepu.fast.core.engine.ViewSource
import dev.deepu.fast.core.present.Attention
import dev.deepu.fast.core.present.RowStatus
import dev.deepu.fast.core.present.ThreadListRow
import dev.deepu.fast.core.present.ThreadListSection
import dev.deepu.fast.core.present.WaitingSignal
import dev.deepu.fast.core.runtime.EnvironmentModel
import dev.deepu.fast.core.runtime.LinkStatus
import dev.deepu.fast.core.runtime.Startup
import dev.deepu.fast.core.runtime.T3Core
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.combine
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
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.shadows.ShadowNotificationManager

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class AttentionNotifierTest {
  private val app get() = RuntimeEnvironment.getApplication()
  private val manager get() = checkNotNull(app.getSystemService(NotificationManager::class.java))
  private val posted get() = manager.activeNotifications.map { it.notification }
  private val active = MutableStateFlow<ThreadRef?>(null)
  private val mode = MutableStateFlow(NotificationMode.All)
  private val mac = ThreadRef(EnvironmentId("mac"), ThreadId("same"))
  private val msi = ThreadRef(EnvironmentId("msi"), mac.threadId)

  private val rows = MutableStateFlow(listOf(idle(mac), idle(msi)))
  private val paired = MutableStateFlow(setOf(mac.environmentId, msi.environmentId))
  private val snapshots = combine(rows, paired) { items, hosts ->
    AttentionSnapshot(items.filter { it.attention != null }, items.mapTo(mutableSetOf()) { it.ref.environmentId }, hosts) { ref ->
      items.any { row ->
        row.ref == ref && row.onHost && (row.attention as? Attention.Waiting)?.signals.orEmpty().none { it.guestCount > 0 }
      }
    }
  }
  private val history get() = app.getSharedPreferences("notification_history", Application.MODE_PRIVATE)

  private fun TestScope.start() = backgroundScope.launch {
    if (Build.VERSION.SDK_INT >= 33) shadowOf(app).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
    AttentionNotifier(app).observe(snapshots, active, mode)
  }.also { runCurrent() }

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

  private fun idle(ref: ThreadRef) = result(ref).copy(attention = null, unread = false, status = RowStatus.Idle)

  private fun request(ref: ThreadRef, id: String, kind: RequestKind = RequestKind.Command) =
    WaitingSignal(ref, PendingRequest(RuntimeRequestId(id), kind, Timestamp(2)), Timestamp(2))

  private fun waiting(vararg signals: WaitingSignal) = result(mac).copy(attention = Attention.Waiting(signals.toList()))

  private fun Notification.target() = LaunchRequest.from(shadowOf(contentIntent).savedIntent, 1).thread

  @Test
  fun launchAndLateHostBacklogsSeedHistoryWithoutHidingLaterEvents() = runTest {
    val cached = waiting(request(mac, "old"))
    rows.value = listOf(cached)
    start()
    assertTrue(posted.isEmpty())
    show(cached, result(msi))
    assertTrue(posted.isEmpty())
    show(waiting(request(mac, "live")), result(msi, 2))
    assertEquals(setOf(mac, msi), posted.map { it.target() }.toSet())
    show()
    show(cached, result(msi))
    assertTrue(posted.isEmpty())
  }

  @Test
  fun aRestartRetainsMatchingPostsAndClearsStaleOnesWithoutAnnouncingBacklog() = runTest {
    val job = start()
    show(result(mac), result(msi))
    job.cancel()
    rows.value = listOf(result(mac), result(msi, 2))
    start()
    assertEquals(mac, posted.single().target())
    show(result(mac), result(msi, 3))
    assertEquals(2, posted.size)
  }

  @Test
  @Config(shadows = [NotificationProbe::class])
  fun restartPreservesThePostedApprovalUntilItClearsWithoutRevivingDismissals() = runTest {
    val guest = WaitingSignal(mac, null, Timestamp.None, guestCount = 1)
    val both = waiting(guest, request(mac, "approve"))
    val job = start()
    show(waiting(guest))
    show(both)
    assertEquals("Approval needed", posted.single().extras.getString(Notification.EXTRA_TEXT))
    val probe = shadowOf(manager) as NotificationProbe
    val count = probe.posts
    job.cancel()
    val restarted = start()
    assertEquals("Approval needed", posted.single().extras.getString(Notification.EXTRA_TEXT))
    assertEquals(count, probe.posts)
    show(waiting(guest))
    assertEquals("Needs your attention", posted.single().extras.getString(Notification.EXTRA_TEXT))
    assertTrue(posted.single().flags and Notification.FLAG_ONLY_ALERT_ONCE != 0)
    restarted.cancel()
    manager.cancelAll()
    start()
    assertTrue(posted.isEmpty())
  }

  @Test
  @Config(shadows = [NotificationProbe::class])
  fun latePairedHostKeepsItsGroupUntilItsFirstSnapshotConfirmsWhatRemains() = runTest {
    val other = mac.copy(threadId = ThreadId("other"))
    val approval = waiting(request(mac, "approve"))
    val job = start()
    show(approval, result(other), result(msi))
    val probe = shadowOf(manager) as NotificationProbe
    val count = probe.posts
    job.cancel()
    rows.value = listOf(idle(msi))
    val restarted = start()
    assertEquals(3, posted.size)
    assertEquals(1, posted.count { it.flags and Notification.FLAG_GROUP_SUMMARY != 0 })
    show(approval, result(other))
    assertEquals(3, posted.size)
    assertEquals(count, probe.posts)
    restarted.cancel()
    rows.value = emptyList()
    start()
    assertEquals(3, posted.size)
    show(idle(mac))
    assertTrue(posted.isEmpty())
  }

  @Test
  fun anEmptyShellClearsAStaleApprovalWithoutAListOrEnvironmentChange() = runTest {
    val job = start()
    show(waiting(request(mac, "approval")))
    job.cancel()
    val shell = MutableStateFlow(ShellView(0, null, ViewSource.Live, Freshness.Syncing))
    val core = object : T3Core by T3Core(corePlatform(app.cacheDir, unused(), unused(), unused(), backgroundScope, { "test" })) {
      override val startup = MutableStateFlow<Startup>(Startup.Ready)
      override val environments = MutableStateFlow(listOf(EnvironmentModel(mac.environmentId, "Mac", "https://mac", LinkStatus.Online)))
      override fun shell(environment: EnvironmentId) = shell
    }
    backgroundScope.launch { AttentionNotifier(app).observe(core, active, mode) }
    runCurrent()
    assertEquals(mac, posted.single().target())
    shell.value = ShellView(1, ShellState.Empty.copy(cursor = Seq(5)), ViewSource.Live, Freshness.Current)
    runCurrent()
    assertTrue(posted.isEmpty())
  }

  @Test
  fun openingTheSummaryTargetWhileOfflineLeavesOnlyAnUngroupedSurvivor() = runTest {
    val other = mac.copy(threadId = ThreadId("other"))
    val job = start()
    show(result(mac), result(other))
    job.cancel()
    rows.value = emptyList()
    start()
    assertEquals(mac, posted.single { it.flags and Notification.FLAG_GROUP_SUMMARY != 0 }.target())
    active.value = mac
    runCurrent()
    val survivor = posted.single()
    assertEquals(other, survivor.target())
    assertNull(survivor.group)
    assertTrue(survivor.flags and Notification.FLAG_ONLY_ALERT_ONCE != 0)
  }

  @Test
  fun aFilteredOfflineSummaryCountsAndOpensOnlyRemainingThreads() = runTest {
    val others = List(2) { mac.copy(threadId = ThreadId("other-$it")) }
    val job = start()
    show(result(mac), result(others.first()), result(others.last()))
    job.cancel()
    rows.value = emptyList()
    start()
    active.value = mac
    runCurrent()
    val summary = posted.single { it.flags and Notification.FLAG_GROUP_SUMMARY != 0 }
    assertEquals(2, summary.number)
    assertTrue(summary.target() in others)
    assertEquals(Notification.GROUP_ALERT_CHILDREN, summary.groupAlertBehavior)
  }

  @Test
  fun unpairingAndTurningOffStillClearPostsWhileHostsAreLoading() = runTest {
    val job = start()
    show(result(mac), result(msi))
    job.cancel()
    rows.value = emptyList()
    start()
    assertEquals(2, posted.size)
    paired.value = setOf(msi.environmentId)
    runCurrent()
    assertEquals(msi, posted.single().target())
    mode.value = NotificationMode.Off
    runCurrent()
    assertTrue(posted.isEmpty())
  }

  @Test
  fun emptyLaunchThenFirstPairingSeedsOnlyTheInitialSnapshot() = runTest {
    rows.value = emptyList()
    start()
    show(result(mac), waiting(request(mac.copy(threadId = ThreadId("child")), "old")))
    assertTrue(posted.isEmpty())
    show(result(mac, 2))
    assertEquals(mac, posted.single().target())
  }

  @Test
  fun aGuestWaitSurvivesCountChangesAndRearmsOnlyOnConfirmedZero() = runTest {
    fun guests(count: Int) = waiting(WaitingSignal(mac, null, Timestamp.None, guestCount = count))
    start()
    show(guests(1))
    val first = posted.single().extras.getString("notification_event")
    show(guests(2))
    assertEquals(first, posted.single().extras.getString("notification_event"))
    show(guests(1))
    assertEquals(first, posted.single().extras.getString("notification_event"))
    show(idle(mac))
    assertTrue(posted.isEmpty())
    show(guests(1))
    assertEquals(mac, posted.single().target())
    manager.cancelAll()
    show()
    show(guests(1))
    assertTrue(posted.isEmpty())
  }

  @Test
  fun aGuestWaitThatClearedWhileStoppedCanAlertAgain() = runTest {
    val guests = waiting(WaitingSignal(mac, null, Timestamp.None, guestCount = 1))
    val job = start()
    show(guests)
    job.cancel()
    rows.value = listOf(idle(mac))
    start()
    assertTrue(posted.isEmpty())
    show(guests)
    assertEquals(mac, posted.single().target())
  }

  @Test
  fun blockingApprovalOutranksANonBlockingQuestionEvenIfItArrivesLater() = runTest {
    val approval = request(mac, "approval")
    val question = request(mac, "question", RequestKind.UserInput)
    val optional = question.copy(request = question.request!!.copy(blocking = false))
    start()
    show(waiting(approval, optional))
    assertEquals("Approval needed", posted.single().extras.getString(Notification.EXTRA_TEXT))
    show(waiting(approval, optional.copy(request = optional.request!!.copy(id = RuntimeRequestId("next")))))
    assertEquals("Approval needed", posted.single().extras.getString(Notification.EXTRA_TEXT))
  }

  @Test
  fun resolvingTheSelectedSignalRestoresTheOlderPendingOneSilentlyUnlessDismissed() = runTest {
    val approval = request(mac, "approval")
    val question = request(mac, "question", RequestKind.UserInput)
    start()
    show(waiting(approval))
    show(waiting(approval, question))
    assertEquals("Question waiting", posted.single().extras.getString(Notification.EXTRA_TEXT))
    show(waiting(approval))
    assertEquals("Approval needed", posted.single().extras.getString(Notification.EXTRA_TEXT))
    assertTrue(posted.single().flags and Notification.FLAG_ONLY_ALERT_ONCE != 0)
    show(waiting(approval, request(mac, "another")))
    manager.cancelAll()
    show(waiting(approval))
    assertTrue(posted.isEmpty())
  }

  @Test
  fun historyEvictsOldestInactiveEntriesAndPreservesLiveRequests() = runTest {
    mode.value = NotificationMode.Off
    start()
    val held = waiting(request(mac, "held"))
    show(held)
    val kept = history.all.keys.single()
    val results = List(511) { result(msi.copy(threadId = ThreadId("t$it")), 100L + it) }
    show(held, *results.toTypedArray())
    show(held, result(msi, 700))
    assertEquals(512, history.all.size)
    assertTrue(history.contains(kept))
    assertFalse(history.all.containsValue(100L))
    assertTrue(history.all.containsValue(700L))
    mode.value = NotificationMode.All
    show(held, result(msi, 700))
    assertTrue(posted.isEmpty())
    show(held, results.first())
    assertEquals(results.first().ref, posted.single().target())
  }

  @Test
  fun anOversizedActiveSnapshotStaysQuietAndDoesNotExceedTheHistoryBudget() = runTest {
    val backlog = List(520) { result(mac.copy(threadId = ThreadId("active$it")), 100L + it) }
    rows.value = backlog
    start()
    assertEquals(512, history.all.size)
    show(*backlog.reversed().toTypedArray())
    assertTrue(posted.isEmpty())
    show(backlog.last(), backlog.first())
    assertTrue(posted.isEmpty())
    show(backlog.last().copy(attention = Attention.Result(null, Timestamp(900), false)))
    assertEquals(backlog.last().ref, posted.single().target())
  }

  @Test
  fun malformedHistoryDoesNotEndObservation() = runTest {
    history.edit().putString("broken", "bad").apply()
    start()
    show(result(mac))
    assertEquals(mac, posted.single().target())
    assertFalse(history.contains("broken"))
  }

  @Test
  @Config(shadows = [NotificationProbe::class])
  fun aPermissionRaceDoesNotStopLaterDelivery() = runTest {
    start()
    val probe = shadowOf(manager) as NotificationProbe
    probe.reject = true
    show(result(mac))
    probe.reject = false
    show(result(msi))
    assertEquals(msi, posted.single().target())
  }

  @Test
  @Config(shadows = [NotificationProbe::class])
  fun offCancelsOnceAndSkipsFurtherNotificationQueries() = runTest {
    start()
    show(result(mac))
    mode.value = NotificationMode.Off
    runCurrent()
    assertTrue(posted.isEmpty())
    val probe = shadowOf(manager) as NotificationProbe
    val queries = probe.queries
    show(result(msi))
    show(result(mac, 2))
    assertEquals(queries, probe.queries)
  }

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
    backgroundScope.launch { AttentionNotifier(app).observe(snapshots, active, prefs.mode) }
    runCurrent()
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

@Implements(NotificationManager::class)
class NotificationProbe : ShadowNotificationManager() {
  var reject = false
  var queries = 0
  var posts = 0

  @Implementation
  override fun notify(tag: String?, id: Int, notification: Notification) {
    if (reject) throw SecurityException()
    posts++
    super.notify(tag, id, notification)
  }

  @Implementation
  override fun getActiveNotifications(): Array<StatusBarNotification> {
    queries++
    return super.getActiveNotifications()
  }
}
