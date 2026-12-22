package dev.deepu.fast.app.nav

import androidx.activity.ComponentActivity
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import dev.deepu.fast.core.EnvironmentId
import dev.deepu.fast.core.ThreadId
import dev.deepu.fast.core.ThreadRef
import dev.deepu.fast.core.actions.ActionId
import dev.deepu.fast.core.actions.ActionsModel
import dev.deepu.fast.core.actions.ThreadChoices
import dev.deepu.fast.core.actions.ThreadCommand
import dev.deepu.fast.core.attach.HeldImages
import dev.deepu.fast.core.attach.ImageRef
import dev.deepu.fast.core.attach.ImageSource
import dev.deepu.fast.core.attach.Intake
import dev.deepu.fast.core.attach.LocalImage
import dev.deepu.fast.core.auth.PairingTarget
import dev.deepu.fast.core.facts.HostFacts
import dev.deepu.fast.core.files.Workspace
import dev.deepu.fast.core.newthread.UnsentThread
import dev.deepu.fast.core.persist.OperationId
import dev.deepu.fast.core.present.AskingChild
import dev.deepu.fast.core.present.ComposerModel
import dev.deepu.fast.core.present.OperationModel
import dev.deepu.fast.core.present.SetupModel
import dev.deepu.fast.core.present.ThreadListModel
import dev.deepu.fast.core.present.ThreadModel
import dev.deepu.fast.core.runtime.AppLifecycle
import dev.deepu.fast.core.runtime.ChildAnswer
import dev.deepu.fast.core.runtime.EnvironmentModel
import dev.deepu.fast.core.runtime.MemoryPressure
import dev.deepu.fast.core.runtime.NetworkEvent
import dev.deepu.fast.core.runtime.PairResult
import dev.deepu.fast.core.runtime.Startup
import dev.deepu.fast.core.runtime.T3Core
import dev.deepu.fast.core.runtime.ThreadAction
import dev.deepu.fast.core.runtime.ThreadHandle
import dev.deepu.fast.core.setup.SetupProgress
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class WarmHandlesTest {
  @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

  private val core = CountingCore()
  private val first = ref("thread-1")
  private val second = ref("thread-2")

  @Test
  fun aPressOpensOneHandleThatTheScreenTakesOnce() {
    val warm = WarmHandles(core)
    warm.press(first)
    val taken = warm.take(first)
    assertSame(core.opened.single(), taken)
    assertNull(warm.take(first))
    warm.clear()
    assertEquals(1, core.live)
  }

  @Test
  fun aPressOnAnotherRowClosesTheFirstHandle() {
    val warm = WarmHandles(core)
    warm.press(first)
    warm.press(second)
    assertEquals(listOf(true, false), core.opened.map { it.closed })
    assertNull(warm.take(first))
  }

  @Test
  fun aLateCancelOfTheFirstPressDoesNotCloseTheSecondPressOnTheSameRow() {
    val warm = WarmHandles(core)
    val press = warm.press(first)
    warm.press(first)
    warm.cancel(press)
    assertEquals(1, core.live)
    assertSame(core.opened.single(), warm.take(first))
  }

  @Test
  fun aLateCancelOfAPressOnAnotherRowDoesNotCloseTheHeldPress() {
    val warm = WarmHandles(core)
    val press = warm.press(first)
    warm.press(second)
    warm.cancel(press)
    assertEquals(1, core.live)
    assertSame(core.opened.last(), warm.take(second))
  }

  @Test
  fun aPressHeldAcrossAnActivityRecreationLeavesNoLease() {
    var warm: WarmHandles? = null
    compose.setContent {
      val remembered = remember { WarmHandles(core) }
      SideEffect { warm = remembered }
    }
    compose.runOnIdle { checkNotNull(warm).press(first) }
    assertEquals(1, core.live)
    compose.activityRule.scenario.recreate()
    compose.waitForIdle()
    assertEquals(0, core.live)
  }

  @Test
  fun aPressHeldThroughAnUnrelatedRedrawKeepsItsHandleUntilTheRouteChanges() {
    val warm = WarmHandles(core)
    val redraws = mutableIntStateOf(0)
    val top = mutableStateOf("home")
    compose.setContent {
      redraws.intValue
      ReleaseWarmOnRouteChange(warm, top.value)
    }
    compose.runOnIdle { warm.press(first) }
    compose.runOnIdle { redraws.intValue++ }
    compose.waitForIdle()
    assertSame(core.opened.single(), warm.held(first))
    compose.runOnIdle { top.value = "list" }
    compose.waitForIdle()
    assertEquals(0, core.live)
  }

  private fun ref(id: String) = ThreadRef(EnvironmentId("env"), ThreadId(id))

  private class CountingHandle(override val ref: ThreadRef) : ThreadHandle {
    var closed = false

    override val model: StateFlow<ThreadModel>
      get() = error("not read")

    override val unclaimed: StateFlow<Int>
      get() = error("not read")

    override val images: StateFlow<HeldImages>
      get() = error("not read")

    override fun attach(images: List<ImageSource>): Deferred<Intake> = error("not called")

    override fun detach(id: String) = Unit

    override fun retryImages() = Unit

    override fun send(text: String, shown: ComposerModel, images: List<LocalImage>): OperationId? = null

    override fun act(action: ThreadAction) = Unit

    override fun retry(operation: OperationModel) = Unit

    override fun discard(operation: OperationModel) = Unit

    override fun edit(text: String) = Unit

    override fun claim(field: String): String? = null

    override fun loadOlder() = Unit

    override fun folds(toggled: Set<String>) = Unit

    override fun viewport(firstRow: String, lastRow: String) = Unit

    override fun presented(model: ThreadModel) = Unit

    override fun close() {
      closed = true
    }
  }

  private class CountingCore : T3Core {
    val opened = ArrayList<CountingHandle>()
    val live: Int
      get() = opened.count { !it.closed }

    override val startup: StateFlow<Startup>
      get() = error("not read")

    override val environments: StateFlow<List<EnvironmentModel>>
      get() = error("not read")

    override val threads: StateFlow<ThreadListModel>
      get() = error("not read")

    override fun start(firstFrame: Deferred<Unit>?) = Unit

    override fun lifecycle(event: AppLifecycle) = Unit

    override fun network(event: NetworkEvent) = Unit

    override fun metered(metered: Boolean) = Unit

    override fun touched() = Unit

    override fun trimMemory(pressure: MemoryPressure) = Unit

    override val facts: StateFlow<Map<EnvironmentId, HostFacts>>
      get() = error("not read")

    override val actions: StateFlow<ActionsModel>
      get() = error("not read")

    override fun perform(ref: ThreadRef, command: ThreadCommand, choices: ThreadChoices?) = error("not called")

    override fun undo(id: ActionId) = error("not called")

    override fun choices(ref: ThreadRef) = error("not called")

    override fun retryAction(id: ActionId) = error("not called")

    override fun dismissAction(id: ActionId) = error("not called")

    override val childAnswers: StateFlow<List<ChildAnswer>>
      get() = error("not read")

    override fun childRequests(parent: ThreadRef, child: AskingChild) = error("not called")

    override fun retryAnswer(answer: ChildAnswer) = error("not called")

    override fun dismissAnswer(answer: ChildAnswer) = error("not called")

    override fun archived(environment: EnvironmentId) = error("not called")

    override fun worktreeSetup(ref: ThreadRef, setups: Flow<SetupModel?>): Flow<SetupProgress?> = error("not called")

    override val unsent: StateFlow<List<UnsentThread>> = MutableStateFlow(emptyList())

    override fun newThread(draft: String?) = error("not called")

    override suspend fun share(id: String, text: String, images: List<ImageSource>, into: String?) = error("not called")

    override fun startAgain(draft: String) = error("not called")

    override fun throwAway(draft: String) = error("not called")

    override fun bringBack(draft: String) = error("not called")

    override fun host(environment: EnvironmentId) = error("not called")

    override fun files(workspace: Workspace) = error("not called")

    override fun waitsFor(ref: ThreadRef) = error("not called")

    override fun folderOf(ref: ThreadRef) = error("not called")

    override fun addToDraft(ref: ThreadRef, text: String) = error("not called")

    override suspend fun imageFile(environment: EnvironmentId, ref: ImageRef) = error("not called")

    override suspend fun imageUnreadable(environment: EnvironmentId, ref: ImageRef) = error("not called")

    override fun rename(environment: EnvironmentId, nickname: String?) = error("not called")

    override fun prefetch(ref: ThreadRef) = Unit

    override fun cancelPrefetch(ref: ThreadRef) = Unit

    override fun threadTitle(ref: ThreadRef) = error("not called")

    override fun thread(ref: ThreadRef): ThreadHandle = CountingHandle(ref).also { opened += it }

    override suspend fun pair(target: PairingTarget): PairResult = error("not called")

    override suspend fun forget(environment: EnvironmentId) = error("not called")

    override suspend fun finishForgetting() = error("not called")

    override suspend fun reset() = Unit

    override suspend fun retry() = Unit
  }
}
