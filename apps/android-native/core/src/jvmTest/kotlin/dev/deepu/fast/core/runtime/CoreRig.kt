package dev.deepu.fast.core.runtime

import dev.deepu.fast.core.EnvironmentId
import dev.deepu.fast.core.ThreadId
import dev.deepu.fast.core.ThreadRef
import dev.deepu.fast.core.auth.ProofKeys
import dev.deepu.fast.core.auth.SealedProofKeys
import dev.deepu.fast.core.engine.AheadLimits
import dev.deepu.fast.core.engine.CountedDispatcher
import dev.deepu.fast.core.engine.EngineBounds
import dev.deepu.fast.core.engine.EngineDispatchers
import dev.deepu.fast.core.engine.HeldDispatcher
import dev.deepu.fast.core.fakehost.FakeHost
import dev.deepu.fast.core.fakehost.FakeWorld
import dev.deepu.fast.core.net.Blobs
import dev.deepu.fast.core.net.HttpTransport
import dev.deepu.fast.core.net.WireSocketFactory
import dev.deepu.fast.core.net.string
import dev.deepu.fast.core.persist.CountingDriver
import dev.deepu.fast.core.persist.DatabaseFiles
import dev.deepu.fast.core.persist.Draft
import dev.deepu.fast.core.persist.JvmDatabaseFiles
import dev.deepu.fast.core.persist.MemoryVault
import dev.deepu.fast.core.persist.StorageDispatchers
import dev.deepu.fast.core.persist.TempStorage
import dev.deepu.fast.core.persist.UserStore
import dev.deepu.fast.core.present.ThreadListRow
import dev.deepu.fast.core.present.ThreadListSection
import java.io.File
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent

internal suspend fun TestScope.paired(): CoreRig {
  val rig = CoreRig(this)
  rig.start()
  rig.pair()
  rig.pass()
  return rig
}

internal const val DEFAULT_WALL_AHEAD_MS = 1_765_780_000_000L + 41L * 24 * 3_600_000

@OptIn(ExperimentalCoroutinesApi::class)
internal class CoreRig(private val test: TestScope, val host: FakeHost = FakeHost(test.backgroundScope)) {
  val temp = TempStorage()
  val world = FakeWorld(host, test.backgroundScope)
  val vault = MemoryVault()
  var proofKeys: ProofKeys = SealedProofKeys(vault)
  var http: HttpTransport = host
  var sockets: WireSocketFactory = host
  var files: DatabaseFiles = JvmDatabaseFiles
  val driver = CountingDriver()
  val errors = ArrayList<Throwable>()
  var bounds = EngineBounds()
  var ahead = AheadLimits()
  var blobs: Blobs = Blobs.NONE
  var appBuild = "build-1"
  var wallAheadMs = DEFAULT_WALL_AHEAD_MS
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
      files = files,
      fileExists = { File(it).exists() },
      vault = vault,
      proofKeys = proofKeys,
      sockets = sockets,
      http = http,
      scope = scope,
      dispatchers = CoreDispatchers(EngineDispatchers(turns, owners, decode), StorageDispatchers(disk, disk, disk), registry),
      nowMs = { test.testScheduler.currentTime + wallAheadMs },
      elapsedMs = { test.testScheduler.currentTime },
      newId = { "id-${++ids}" },
      onError = errors::add,
      appBuild = { appBuild },
      bounds = bounds,
      ahead = ahead,
      blobs = blobs,
    )

  fun start(beforeStart: T3Core.() -> Unit = {}): T3Core {
    val job = Job(test.backgroundScope.coroutineContext[Job])
    process = job
    core = T3Core(platform(CoroutineScope(test.backgroundScope.coroutineContext + job)))
    core.beforeStart()
    core.start()
    test.runCurrent()
    return core
  }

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

  fun row(ref: ThreadRef): ThreadListRow? = core.threads.value.rows.firstOrNull { it.ref == ref }

  fun section(ref: ThreadRef): ThreadListSection? = row(ref)?.section

  fun sent(): List<String?> = world.ledger.committed.values.map { it.string("type") }.filter { it != "thread.visit" }

  fun offline() {
    host.refuseUpgrades = 503
    host.killAll()
    pass()
  }

  fun screen(ref: ThreadRef): ScreenScript = screenOn(core.thread(ref))

  fun screenOn(handle: ThreadHandle): ScreenScript =
    ScreenScript(handle, CoroutineScope(test.backgroundScope.coroutineContext + UnconfinedTestDispatcher(test.testScheduler)))

  private fun <T> onDisk(read: suspend (UserStore) -> T): T =
    runBlocking(Dispatchers.IO) {
      val user = UserStore.open(CountingDriver(), temp.paths.user, Dispatchers.IO).first
      try {
        read(user)
      } finally {
        user.close()
      }
    }

  fun stored(ref: ThreadRef): Pair<Draft?, List<String?>> =
    onDisk { user ->
      user.draft(ref.environmentId, ref.threadId) to user.operations(ref.environmentId).filter { it.thread == ref.threadId }.map { (it.kind as? dev.deepu.fast.core.outbox.OperationKind.Message)?.text }
    }

  fun addedAtMs(env: EnvironmentId): Long = onDisk { checkNotNull(it.registration(env)).addedAtMs }

  fun freezeAfterSubmit() {
    driver.afterCommit = { _, writes ->
      if (writes.any { it.startsWith("INSERT INTO outbox(") }) {
        driver.afterCommit = null
        for (held in listOf(turns, owners, decode, disk, registry)) held.holding = true
      }
    }
  }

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
