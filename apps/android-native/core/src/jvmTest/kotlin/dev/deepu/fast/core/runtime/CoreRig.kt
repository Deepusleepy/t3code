package dev.deepu.fast.core.runtime

import dev.deepu.fast.core.EnvironmentId
import dev.deepu.fast.core.ThreadId
import dev.deepu.fast.core.ThreadRef
import dev.deepu.fast.core.engine.CountedDispatcher
import dev.deepu.fast.core.engine.EngineBounds
import dev.deepu.fast.core.engine.EngineDispatchers
import dev.deepu.fast.core.engine.HeldDispatcher
import dev.deepu.fast.core.fakehost.FakeHost
import dev.deepu.fast.core.fakehost.FakeWorld
import dev.deepu.fast.core.persist.CountingDriver
import dev.deepu.fast.core.persist.Draft
import dev.deepu.fast.core.persist.JvmDatabaseFiles
import dev.deepu.fast.core.persist.MemoryLegacySecrets
import dev.deepu.fast.core.persist.MemoryVault
import dev.deepu.fast.core.persist.StorageDispatchers
import dev.deepu.fast.core.persist.TempStorage
import dev.deepu.fast.core.persist.UserStore
import dev.deepu.fast.core.present.ComposerModel
import dev.deepu.fast.core.present.ThreadModel
import dev.deepu.fast.core.present.ThreadStatus
import java.io.File
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent

/**
 * One app process of [T3Core] against [FakeWorld] on virtual time: the real registry, engines,
 * stores and drafts, with nothing replaced but the socket, the vault and the clock. [restart] ends
 * the process as a kill does and starts another over the same files.
 */
@OptIn(ExperimentalCoroutinesApi::class)
internal class CoreRig(private val test: TestScope, val host: FakeHost = FakeHost(test.backgroundScope)) {
  val temp = TempStorage()
  val world = FakeWorld(host, test.backgroundScope)
  val vault = MemoryVault()
  var legacy: MemoryLegacySecrets? = null
  val driver = CountingDriver()
  val errors = ArrayList<Throwable>()
  var bounds = EngineBounds()
  var wallAheadMs = 1_765_780_000_000L + 41L * 24 * 3_600_000
  private val dispatcher = StandardTestDispatcher(test.testScheduler)
  val pool = CountedDispatcher(dispatcher)
  val turns = HeldDispatcher(pool)
  val owners = HeldDispatcher(pool)
  val decode = HeldDispatcher(dispatcher)
  val disk = HeldDispatcher(dispatcher)
  val registry = HeldDispatcher(dispatcher)
  private var ids = 0
  private var process: Job? = null
  lateinit var core: T3Core

  fun platform(scope: CoroutineScope): CorePlatform =
    CorePlatform(
      driver = driver,
      paths = temp.paths,
      files = JvmDatabaseFiles,
      fileExists = { File(it).exists() },
      vault = vault,
      legacySecrets = legacy,
      sockets = host,
      http = host,
      scope = scope,
      dispatchers = CoreDispatchers(EngineDispatchers(turns, owners, decode), StorageDispatchers(disk, disk, disk), registry),
      nowMs = { test.testScheduler.currentTime + wallAheadMs },
      elapsedMs = { test.testScheduler.currentTime },
      newId = { "id-${++ids}" },
      onError = errors::add,
      bounds = bounds,
    )

  /** A new process: a core over the files as they are, started, run until nothing is left to do now. */
  fun start(): T3Core {
    val job = Job(test.backgroundScope.coroutineContext[Job])
    process = job
    core = T3Core(platform(CoroutineScope(test.backgroundScope.coroutineContext + job)))
    core.start()
    test.runCurrent()
    return core
  }

  /** Ends the process at once, as a kill does: nothing more of it runs. */
  fun kill() {
    process?.cancel()
    host.killAll()
    for (held in listOf(turns, owners, decode, disk, registry)) held.drop()
    test.runCurrent()
  }

  fun restart(): T3Core {
    kill()
    return start()
  }

  suspend fun pair(): EnvironmentId {
    val result = core.pair(FakeWorld.PAIRING_LINK)
    return assertIs<PairResult.Paired>(result).environment
  }

  fun ref(index: Int): ThreadRef = ThreadRef(EnvironmentId(FakeWorld.ENVIRONMENT), ThreadId(world.threadIds[index]))

  fun pass(ms: Long = 100) {
    test.advanceTimeBy(ms)
    test.runCurrent()
  }

  fun settle() = test.runCurrent()

  /** A screen on [ref], drawn while the app is in front. */
  fun screen(ref: ThreadRef): ScreenScript = screenOn(core.thread(ref))

  /** A screen drawn from [handle], as a screen that takes over a warm handle is. */
  fun screenOn(handle: ThreadHandle): ScreenScript = ScreenScript(handle, CoroutineScope(test.backgroundScope.coroutineContext + UnconfinedTestDispatcher(test.testScheduler)))

  /** What user.db holds right now, read through a connection of its own. */
  fun stored(ref: ThreadRef): Pair<Draft?, List<String?>> {
    return runBlocking(Dispatchers.IO) {
      val user = UserStore.open(CountingDriver(), temp.paths.user, Dispatchers.IO)
      try {
        user.draft(ref.environmentId, ref.threadId) to user.operations(ref.environmentId).filter { it.thread == ref.threadId }.map { (it.kind as? dev.deepu.fast.core.outbox.OperationKind.Message)?.text }
      } finally {
        user.close()
      }
    }
  }

  /** From the next commit that adds an outbox row, nothing more of this process runs until [kill]. */
  fun freezeAfterSubmit() {
    driver.afterCommit = { _, writes ->
      if (writes.any { it.startsWith("INSERT INTO outbox(") }) {
        driver.afterCommit = null
        for (held in listOf(turns, owners, decode, disk, registry)) held.holding = true
      }
    }
  }

  /** Leaves [text] as the stored draft of [ref] the way a user does: typed, then the screen closed. */
  fun storeDraft(ref: ThreadRef, text: String) {
    val screen = screen(ref)
    pass()
    screen.type(text)
    screen.leave()
    settle()
    assertEquals(text, stored(ref).first?.text)
  }

  fun assertQuiet() = assertEquals(emptyList(), errors.map { it.toString() })
}
