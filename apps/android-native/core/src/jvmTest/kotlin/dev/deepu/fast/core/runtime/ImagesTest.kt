package dev.deepu.fast.core.runtime

import dev.deepu.fast.core.EnvironmentId
import dev.deepu.fast.core.attach.HeldImages
import dev.deepu.fast.core.attach.ImageRef
import dev.deepu.fast.core.attach.ImageService
import dev.deepu.fast.core.attach.ImageSource
import dev.deepu.fast.core.attach.Intake
import dev.deepu.fast.core.attach.PreparedImage
import dev.deepu.fast.core.attach.StoredRead
import dev.deepu.fast.core.fakehost.ClientRequest
import dev.deepu.fast.core.fakehost.FakeAttachments
import dev.deepu.fast.core.fakehost.FakeWorld
import dev.deepu.fast.core.fakehost.Reply
import dev.deepu.fast.core.net.FileBlobs
import dev.deepu.fast.core.net.string
import dev.deepu.fast.core.newthread.LaunchPhase
import dev.deepu.fast.core.newthread.NewThreadHandle
import dev.deepu.fast.core.newthread.StartBlocker
import dev.deepu.fast.core.present.UserMessageRow
import java.io.File
import java.io.IOException
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/** Images through the real core, the real file transport, and a host that serves upstream's upload and asset routes. */
@OptIn(ExperimentalCoroutinesApi::class)
class ImagesTest {
  private val env = EnvironmentId(FakeWorld.ENVIRONMENT)

  private class Rig(val core: CoreRig) {
    val own = File(core.temp.dir, "images").apply { mkdirs() }
    val cache = File(core.temp.dir, "image-cache")
    private var made = 0

    fun prepared(name: String = "shot-${++made}.png", bytes: ByteArray = ByteArray(1_000 + made) { (it * 31 + made).toByte() }): PreparedImage {
      val file = File(own, name).apply { writeBytes(bytes) }
      val thumb = File(own, "$name.thumb").apply { writeBytes(bytes.copyOf(16)) }
      return PreparedImage(file.path, thumb.path, name, "image/png", bytes.size.toLong(), 4, 4)
    }

    fun picked(vararg images: PreparedImage): List<ImageSource> = images.map { image -> ImageSource { image } }
  }

  private suspend fun TestScope.rig(uploads: Boolean = true): Rig {
    val core = CoreRig(this)
    core.world.attachments.enabled = uploads
    val rig = Rig(core)
    core.blobs = FileBlobs({ core.world.attachments.transport }, rig.own, rig.cache, io = StandardTestDispatcher(testScheduler))
    core.start()
    core.pair()
    core.pass()
    return rig
  }

  private fun CoreRig.until(handle: NewThreadHandle, done: (dev.deepu.fast.core.newthread.NewThreadModel) -> Boolean) {
    var waited = 0L
    while (!done(handle.model.value) && waited < 60_000) {
      pass(100)
      waited += 100
    }
  }

  private fun busy(request: ClientRequest): Reply =
    Reply.Fail(
      JsonObject(
        mapOf(
          "_tag" to JsonPrimitive("OrchestrationV2ThreadLaunchError"), "commandId" to JsonPrimitive(request.payload.string("commandId")),
          "projectId" to JsonPrimitive(request.payload.string("projectId")), "message" to JsonPrimitive("Busy."),
        )
      )
    )

  private fun launchedAttachments(request: JsonObject): List<JsonObject> = ((request["initialMessage"] as JsonObject)["attachments"] as JsonArray).map { it as JsonObject }

  @Test
  fun anImageSentFromTheComposerReachesTheHostByteForByteAndAnotherDeviceFetchesTheSameBytes() = runTest {
    val rig = rig()
    val core = rig.core
    val screen = core.screen(core.ref(1))
    core.pass()
    val bytes = ByteArray(4_321) { (it % 251).toByte() }
    screen.handle.attach(rig.picked(rig.prepared("photo.png", bytes)))
    core.pass()
    val shown = screen.handle.images.value.images
    assertEquals(listOf("photo.png"), shown.map { it.name })
    assertNotNull(screen.handle.send("", screen.model.composer, shown))
    core.pass(2_000)

    val stored = core.world.attachments.stored.values.single()
    assertContentEquals(bytes, stored.bytes)
    assertEquals(listOf(204), core.world.attachments.posts.map { it.second })
    val row = screen.model.rows.filterIsInstance<UserMessageRow>().last()
    assertEquals(listOf(stored.id), row.attachments.map { it.id })

    val elsewhere = async { core.core.imageFile(env, ImageRef("from-another-device", stored.id, stored.name, stored.mimeType, stored.bytes.size.toLong())) }
    core.pass()
    val fetched = assertNotNull(elsewhere.await())
    assertTrue(fetched.path.startsWith(rig.cache.path))
    assertContentEquals(bytes, File(fetched.path).readBytes())
    core.assertQuiet()
  }

  @Test
  fun aComposerHoldingImagesOnAHostThatTakesNoUploadsNeverSendsThem() = runTest {
    val rig = rig(uploads = false)
    val core = rig.core
    val screen = core.screen(core.ref(1))
    core.pass()
    screen.handle.attach(rig.picked(rig.prepared()))
    core.pass()
    val shown = screen.handle.images.value.images
    assertEquals(1, shown.size)
    assertNull(screen.handle.send("Look", screen.model.composer, shown))
    core.pass(2_000)
    assertEquals(shown, screen.handle.images.value.images)
    assertEquals(emptyList(), core.host.requestsFor(FakeAttachments.MINT))
    assertTrue(core.world.ledger.texts().none { it == "Look" })
  }

  @Test
  fun imagesSharedWhileALaunchIsLockedAreKeptAndJoinTheNextDraft() = runTest {
    val rig = rig()
    val core = rig.core
    core.world.launchScript = ::busy
    val handle = core.core.newThread()
    handle.attach(rig.picked(rig.prepared("first.png")))
    core.pass()
    handle.edit("With a picture")
    core.pass()
    handle.start(handle.model.value, "With a picture")
    core.until(handle) { it.locked && it.phase is LaunchPhase.Failed }
    assertTrue(handle.model.value.locked)

    val shared = rig.prepared("shared.png")
    core.core.newThread().apply {
      attach(rig.picked(shared))
      close()
    }
    core.pass()
    assertEquals(listOf("first.png"), handle.model.value.images.map { it.name })
    assertEquals(1, handle.model.value.keptImages)
    assertTrue(File(shared.path).exists())

    core.world.launchScript = null
    handle.start(handle.model.value, "")
    core.until(handle) { it.phase is LaunchPhase.Started }
    core.pass()
    val launches = core.host.requestsFor(FakeWorld.LAUNCH)
    assertEquals(1, launchedAttachments(launches.last().payload).size)
    assertEquals(listOf("first.png"), core.world.attachments.stored.values.map { it.name })
    assertEquals(listOf("shared.png"), handle.model.value.images.map { it.name })
    assertEquals(0, handle.model.value.keptImages)
  }

  @Test
  fun imagesStillBeingMadeReadyHoldTheSendAndLandInTheComposerAfterTheScreenCloses() = runTest {
    val rig = rig()
    val core = rig.core
    val screen = core.screen(core.ref(1))
    core.pass()
    val ready = CompletableDeferred<Unit>()
    val slow = rig.prepared("slow.png")
    val intake = screen.handle.attach(listOf(ImageSource { ready.await(); slow }))
    core.pass()
    assertEquals(1, screen.handle.images.value.preparing)
    assertNull(screen.handle.send("Wait for it", screen.model.composer, emptyList()))
    screen.leave()
    core.pass()
    ready.complete(Unit)
    core.pass()
    assertEquals(Intake(added = 1, noRoom = 0, notKept = 0, unusable = 0), intake.await())
    val again = core.screen(core.ref(1))
    core.pass()
    assertEquals(listOf("slow.png"), again.handle.images.value.images.map { it.name })
    assertEquals(0, again.handle.images.value.preparing)
    assertTrue(core.world.ledger.texts().none { it == "Wait for it" })
  }

  @Test
  fun everyPhotoOfAMessageStaysItselfWhileAnotherDeviceMovesAndRemovesPhotosAndAfterARestart() = runTest {
    val rig = rig()
    val core = rig.core
    val ref = core.ref(1)
    val screen = core.screen(ref)
    core.pass()
    val sent = listOf("a.jpg", "b.jpg", "c.jpg").mapIndexed { index, file -> rig.prepared(file, ByteArray(100) { index.toByte() }).copy(name = "image.jpg") }
    screen.handle.attach(rig.picked(*sent.toTypedArray()))
    core.pass()
    assertNotNull(screen.handle.send("", screen.model.composer, screen.handle.images.value.images))
    core.pass(2_000)
    val message = screen.model.rows.filterIsInstance<UserMessageRow>().last().messageId.value

    suspend fun shown(on: ScreenScript): List<String> {
      val files = on.model.rows.filterIsInstance<UserMessageRow>().last().attachments.map { async { core.core.imageFile(env, ImageRef(message, it.id, it.name, it.mimeType, it.sizeBytes, it.sentAs)) } }
      core.pass()
      return files.map { assertNotNull(it.await()).path }
    }
    val (a, b, c) = sent.map { it.path }
    assertEquals(listOf(a, b, c), shown(screen))
    core.world.editImages(ref.threadId.value, message) { it.reversed() }
    core.pass()
    assertEquals(listOf(c, b, a), shown(screen))
    core.world.editImages(ref.threadId.value, message) { images -> images.filterIndexed { index, _ -> index != 1 } }
    core.pass()
    assertEquals(listOf(c, a), shown(screen))
    core.restart()
    val again = core.screen(ref)
    core.pass(2_000)
    assertEquals(listOf(c, a), shown(again))
    assertEquals(0, core.host.requestsFor(ASSET).size)
  }

  @Test
  fun photosEditedOnAnotherDeviceBeforeThisOneShowedThemAreTheHostsNotAGuess() = runTest {
    val rig = rig()
    val core = rig.core
    val ref = core.ref(1)
    val screen = core.screen(ref)
    core.pass()
    screen.handle.attach(rig.picked(*Array(2) { index -> rig.prepared("$index.jpg", ByteArray(100) { index.toByte() }).copy(name = "image.jpg") }))
    core.pass()
    assertNotNull(screen.handle.send("", screen.model.composer, screen.handle.images.value.images))
    core.pass(2_000)
    val message = screen.model.rows.filterIsInstance<UserMessageRow>().last().messageId.value
    core.world.editImages(ref.threadId.value, message) { it.reversed() }
    core.pass()
    val chips = screen.model.rows.filterIsInstance<UserMessageRow>().last().attachments
    val files = chips.map { async { core.core.imageFile(env, ImageRef(message, it.id, it.name, it.mimeType, it.sizeBytes, it.sentAs)) } }
    core.pass()
    for ((chip, file) in chips zip files) assertContentEquals(core.world.attachments.stored.getValue(chip.id).bytes, File(assertNotNull(file.await()).path).readBytes())
    assertEquals(2, core.host.requestsFor(ASSET).size)
  }

  @Test
  fun aSentPhotoWhoseCopyOnThisDeviceCannotBeShownComesFromTheHost() = runTest {
    val rig = rig()
    val core = rig.core
    val screen = core.screen(core.ref(1))
    core.pass()
    val bytes = ByteArray(2_000) { (it % 251).toByte() }
    screen.handle.attach(rig.picked(rig.prepared("photo.png", bytes)))
    core.pass()
    assertNotNull(screen.handle.send("", screen.model.composer, screen.handle.images.value.images))
    core.pass(2_000)
    val row = screen.model.rows.filterIsInstance<UserMessageRow>().last()
    val ref = row.attachments.single().let { ImageRef(row.messageId.value, it.id, it.name, it.mimeType, it.sizeBytes, it.sentAs) }
    val own = async { core.core.imageFile(env, ref) }
    core.pass()
    assertTrue(assertNotNull(own.await()).path.startsWith(rig.own.path))
    val fetched =
      async {
        core.core.imageUnreadable(env, ref)
        core.core.imageFile(env, ref)
      }
    core.pass()
    val replaced = File(assertNotNull(fetched.await()).path)
    assertFalse(replaced.path.startsWith(rig.own.path))
    assertContentEquals(bytes, replaced.readBytes())
  }

  @Test
  fun imagesADeviceCannotReadYetAfterARestartAreNotTakenForNoneAndShowOnceTheyCanBeRead() = runTest {
    val rig = rig()
    val core = rig.core
    val before = core.screen(core.ref(1))
    core.pass()
    before.handle.attach(rig.picked(rig.prepared("kept.png")))
    core.core.newThread().apply {
      attach(rig.picked(rig.prepared("draft.png")))
      core.pass()
      close()
    }
    core.driver.failEvery = { sql -> IOException("busy").takeIf { sql.startsWith(READ_TRAY) } }
    core.restart()
    core.pass()
    val screen = core.screen(core.ref(1))
    val launch = core.core.newThread()
    core.pass()
    assertEquals(StoredRead.Reading, screen.handle.images.value.stored)
    assertTrue(StartBlocker.ImagesLoading in launch.model.value.blockers)

    core.driver.failEvery = null
    core.pass(2_000)
    assertEquals(listOf("kept.png"), screen.handle.images.value.images.map { it.name })
    assertEquals(StoredRead.Done, screen.handle.images.value.stored)
    assertEquals(listOf("draft.png"), launch.model.value.images.map { it.name })
    assertFalse(StartBlocker.ImagesLoading in launch.model.value.blockers)
  }

  @Test
  fun anImageTheStoreCannotTakeIsCountedAsNotAddedAndNothingIsLeftPreparing() = runTest {
    val rig = rig()
    val core = rig.core
    val screen = core.screen(core.ref(1))
    core.pass()
    core.driver.failStatement = { sql -> IllegalStateException("disk full").takeIf { sql.startsWith("INSERT INTO images(") } }
    val intake = screen.handle.attach(rig.picked(rig.prepared("lost.png")))
    core.pass()
    assertEquals(Intake(added = 0, noRoom = 0, notKept = 1, unusable = 0), intake.await())
    assertEquals(HeldImages.NONE, screen.handle.images.value)
  }

  @Test
  fun aStartedLaunchsImagesNeverShowInTheNextDraftWhileStorageKeepsFailingToReadOrMoveThem() = runTest {
    val rig = rig()
    val core = rig.core
    val handle = core.core.newThread()
    handle.attach(rig.picked(rig.prepared("sent.png")))
    core.pass()
    handle.edit("With a picture")
    core.pass()
    core.world.launchScript = {
      core.driver.failEvery = { sql -> IOException("disk full").takeIf { sql.startsWith("UPDATE images SET kind = ") || "FROM images" in sql } }
      null
    }
    handle.start(handle.model.value, "With a picture")
    core.until(handle) { it.phase is LaunchPhase.Started }
    core.pass(5_000)
    assertTrue(handle.model.value.images.none { it.name == "sent.png" })
    assertTrue(core.core.newThread().model.value.images.none { it.name == "sent.png" })
  }

  @Test
  fun aRetriedLaunchHidesOnlyTheImageItSentAndTheOneThatArrivedAfterTheDrawStaysWhileStorageKeepsRefusingToMoveIt() = runTest {
    val rig = rig()
    val core = rig.core
    core.world.launchScript = ::busy
    val handle = core.core.newThread()
    handle.attach(rig.picked(rig.prepared("sent.png")))
    core.pass()
    handle.edit("With a picture")
    core.pass()
    val drawn = handle.model.value
    handle.attach(rig.picked(rig.prepared("late.png")))
    core.pass()
    handle.start(drawn, "With a picture")
    core.until(handle) { it.locked && it.phase is LaunchPhase.Failed }

    core.world.launchScript = null
    core.driver.failEvery = { sql -> IOException("disk full").takeIf { sql.startsWith("UPDATE images SET kind = ") } }
    handle.start(handle.model.value, "")
    core.until(handle) { it.phase is LaunchPhase.Started }
    core.pass(5_000)
    assertEquals(1, launchedAttachments(core.host.requestsFor(FakeWorld.LAUNCH).last().payload).size)
    assertEquals(listOf("late.png"), handle.model.value.images.map { it.name })
  }

  @Test
  fun aLaunchsImageStaysWithItsMessageWhenMovingItFailsOnceAndOnlyTheKeptImageReachesTheNextDraftAfterARestart() = runTest {
    val rig = rig()
    val core = rig.core
    core.world.launchScript = ::busy
    val handle = core.core.newThread()
    handle.attach(rig.picked(rig.prepared("sent.png")))
    core.pass()
    handle.edit("With a picture")
    core.pass()
    handle.start(handle.model.value, "With a picture")
    core.until(handle) { it.locked && it.phase is LaunchPhase.Failed }
    core.core.newThread().apply {
      attach(rig.picked(rig.prepared("kept.png")))
      close()
    }
    core.pass()

    core.world.launchScript = null
    core.driver.failStatement = { sql -> IOException("disk full").takeIf { sql.startsWith("UPDATE images SET kind = ") } }
    handle.start(handle.model.value, "")
    core.until(handle) { it.phase is LaunchPhase.Started }
    core.pass(2_000)
    core.restart()
    core.pass()

    val next = core.core.newThread()
    core.pass()
    assertFalse(next.model.value.locked)
    assertEquals(listOf("kept.png"), next.model.value.images.map { it.name })
    val launched = core.host.requestsFor(FakeWorld.LAUNCH).last().payload
    val messageId = ((launched["initialMessage"] as JsonObject)["messageId"] as JsonPrimitive).content
    val shown = async { core.core.imageFile(env, launchedAttachments(launched).single().let { ImageRef(messageId, it.string("id")!!, it.string("name")!!, it.string("mimeType")!!, (it["sizeBytes"] as JsonPrimitive).content.toLong(), sentAs = 0) }) }
    core.pass()
    assertTrue(assertNotNull(shown.await()).path.startsWith(rig.own.path))
  }

  @Test
  fun forgettingAHostAndPairingItAgainLeavesNoImageOfItsBehindAndTheComposerStillSends() = runTest {
    val rig = rig()
    val core = rig.core
    val before = core.screen(core.ref(1))
    core.pass()
    before.handle.attach(rig.picked(rig.prepared("left.png")))
    core.pass()
    assertEquals(1, before.handle.images.value.images.size)
    before.leave()
    rig.cache.mkdirs()
    val fetched = File(rig.cache, ImageService.cacheName(env, "fetched")).apply { writeBytes(ByteArray(8)) }
    val elsewhere = File(rig.cache, ImageService.cacheName(EnvironmentId("elsewhere"), "fetched")).apply { writeBytes(ByteArray(8)) }

    core.core.forget(env)
    core.pass()
    core.pair()
    core.pass()

    assertFalse(fetched.exists())
    assertTrue(elsewhere.exists())
    val after = core.screen(core.ref(1))
    core.pass()
    assertEquals(emptyList(), after.handle.images.value.images)
    after.handle.attach(rig.picked(rig.prepared("new.png")))
    core.pass()
    val shown = after.handle.images.value.images
    assertEquals(listOf("new.png"), shown.map { it.name })
    assertNotNull(after.handle.send("After pairing again", after.model.composer, shown))
    core.pass(2_000)
    assertEquals(listOf("new.png"), core.world.attachments.stored.values.map { it.name })
    assertTrue(core.world.ledger.texts().any { it == "After pairing again" })
  }

  @Test
  fun aResetRemovesEveryImageFileEvenOnesJustMade() = runTest {
    val rig = rig()
    val core = rig.core
    core.core.newThread().apply {
      attach(rig.picked(rig.prepared()))
      close()
    }
    val screen = core.screen(core.ref(1))
    core.pass()
    screen.handle.attach(rig.picked(rig.prepared()))
    core.pass()
    rig.cache.mkdirs()
    File(rig.cache, "fetched").writeBytes(ByteArray(8))
    assertTrue(rig.own.list()!!.isNotEmpty())
    screen.leave()
    val resetting = async { core.core.reset() }
    core.pass()
    resetting.await()
    assertIs<Startup.Ready>(core.core.startup.value)
    assertEquals(emptyList(), rig.own.list()!!.toList())
    assertEquals(emptyList(), rig.cache.list()!!.toList())
  }

  @Test
  fun storageThatNeverReadsADraftsPhotosIsAskedABitThenLeftAloneWhileTextStillGoesAndThePhotosWait() = runTest {
    val rig = rig()
    val core = rig.core
    val before = core.screen(core.ref(1))
    core.pass()
    before.handle.attach(rig.picked(rig.prepared("kept.png")))
    core.core.newThread().apply {
      attach(rig.picked(rig.prepared("draft.png")))
      core.pass()
      close()
    }
    var reads = 0
    core.driver.failEvery = { sql -> if (sql.startsWith(READ_TRAY)) IOException("busy").also { reads++ } else null }
    core.restart()
    core.pass(5_000)
    assertEquals(0, reads, "nothing on screen needs a photo yet")
    core.errors.clear()

    val glance = core.screen(core.ref(1))
    core.pass(10)
    glance.leave()
    core.pass(60_000)
    assertEquals(1, reads)
    val screen = core.screen(core.ref(1))
    val launch = core.core.newThread()
    core.pass(3_600_000)
    assertTrue(reads < 20, "$reads reads")
    assertEquals(4, core.errors.size, "one for each time a draft was opened")
    assertEquals(StoredRead.Failed, screen.handle.images.value.stored)
    assertTrue(launch.model.value.imagesUnread)

    assertNotNull(screen.handle.send("Only words", screen.model.composer, emptyList()))
    launch.edit("Only words too")
    core.pass()
    assertEquals(emptySet(), launch.model.value.blockers)
    launch.start(launch.model.value, "Only words too")
    core.until(launch) { it.phase is LaunchPhase.Started }
    assertTrue(core.world.ledger.texts().any { it == "Only words" })
    assertEquals(emptyList(), launchedAttachments(core.host.requestsFor(FakeWorld.LAUNCH).last().payload))

    core.driver.failEvery = null
    screen.handle.retryImages()
    launch.retryImages()
    core.pass()
    assertEquals(listOf("kept.png"), screen.handle.images.value.images.map { it.name })
    assertEquals(listOf("draft.png"), launch.model.value.images.map { it.name })
  }

  private companion object {
    const val ASSET = "assets.createUrl"
    const val READ_TRAY = "SELECT id, name, mime, size, width, height, path, thumb FROM images WHERE kind = ?"
  }
}
