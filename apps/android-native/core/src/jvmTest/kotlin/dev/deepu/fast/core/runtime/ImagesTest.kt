package dev.deepu.fast.core.runtime

import dev.deepu.fast.core.EnvironmentId
import dev.deepu.fast.core.attach.HeldImages
import dev.deepu.fast.core.attach.ImageRef
import dev.deepu.fast.core.attach.ImageService
import dev.deepu.fast.core.attach.ImageSource
import dev.deepu.fast.core.attach.Intake
import dev.deepu.fast.core.attach.PreparedImage
import dev.deepu.fast.core.attach.StoredRead
import dev.deepu.fast.core.fakehost.FakeAttachments
import dev.deepu.fast.core.fakehost.FakeWorld
import dev.deepu.fast.core.fakehost.Reply
import dev.deepu.fast.core.net.Blobs
import dev.deepu.fast.core.net.FileBlobs
import dev.deepu.fast.core.net.string
import dev.deepu.fast.core.newthread.LaunchFailure
import dev.deepu.fast.core.newthread.LaunchPhase
import dev.deepu.fast.core.newthread.NewThreadHandle
import dev.deepu.fast.core.newthread.StartBlocker
import dev.deepu.fast.core.newthread.UnsentState
import dev.deepu.fast.core.present.ComposerModel
import dev.deepu.fast.core.present.SendOffer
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
  fun textAndImagesSharedWhileAThreadIsStartingBecomeADraftOfTheirOwn() = runTest {
    val rig = rig()
    val core = rig.core
    core.world.launchScript = { Reply.Silent }
    val handle = core.core.newThread()
    handle.attach(rig.picked(rig.prepared("first.png")))
    core.pass()
    handle.edit("With a picture")
    core.pass()
    handle.start(handle.model.value, "With a picture")
    core.pass(500)
    assertEquals(LaunchPhase.Starting, handle.model.value.phase)

    val shared = rig.prepared("shared.png")
    val sharing = async { core.core.share("share-1", "Shared words", rig.picked(shared)) }
    core.pass()
    val went = checkNotNull(sharing.await())
    assertTrue(went.saved && went.draft != handle.draft)
    assertEquals(listOf("first.png"), handle.model.value.images.map { it.name })

    core.world.launchScript = null
    core.host.connections.last().kill()
    core.until(handle) { it.canStart }
    handle.start(handle.model.value, "")
    core.until(handle) { it.phase is LaunchPhase.Started }
    core.pass()
    assertEquals(1, launchedAttachments(core.host.requestsFor(FakeWorld.LAUNCH).last().payload).size)
    assertEquals(listOf("first.png"), core.world.attachments.stored.values.map { it.name })
    core.restart()
    core.pass()
    assertEquals(listOf(went.draft), core.core.unsent.value.map { it.draft })
    val next = core.core.newThread(went.draft)
    core.pass()
    assertEquals("Shared words" to listOf("shared.png"), next.holds())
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

  private suspend fun Rig.sendTwinPhotos(screen: ScreenScript, count: Int, composer: ComposerModel, offer: SendOffer = composer.offer): List<PreparedImage> {
    val photos = List(count) { index -> prepared("$index.jpg", ByteArray(100) { index.toByte() }).copy(name = "image.jpg") }
    screen.handle.attach(picked(*photos.toTypedArray()))
    core.pass()
    assertNotNull(screen.handle.send("", composer, screen.handle.images.value.images, offer))
    core.pass(2_000)
    return photos
  }

  private suspend fun TestScope.photosShown(core: CoreRig, screen: ScreenScript): List<File> {
    val row = screen.model.rows.filterIsInstance<UserMessageRow>().last()
    val files = row.attachments.map { async { core.core.imageFile(env, ImageRef(row.messageId.value, it.id, it.name, it.mimeType, it.sizeBytes, it.sentAs)) } }
    core.pass()
    return files.map { File(assertNotNull(it.await()).path) }
  }

  @Test
  fun everyPhotoOfASteerTheHostPutsBackStaysItselfWhileAnotherDeviceMovesAndRemovesPhotosAndAfterARestart() = runTest {
    val rig = rig()
    val core = rig.core
    val ref = core.ref(1)
    val thread = ref.threadId.value
    val screen = core.screen(ref)
    core.pass()
    val idle = screen.model.composer
    core.world.ask(thread, emptyList())
    core.pass()
    val (a, b, c) = rig.sendTwinPhotos(screen, 3, idle).map { File(it.path) }
    assertEquals(listOf(a, b, c), photosShown(core, screen))
    val message = screen.model.rows.filterIsInstance<UserMessageRow>().last().messageId.value
    core.world.putBack(thread, message)
    core.world.editImages(thread, message) { it.reversed() }
    core.world.editImages(thread, message) { images -> images.filterIndexed { index, _ -> index != 1 } }
    core.world.complete(thread)
    core.pass(2_000)
    assertEquals(listOf(c, a), photosShown(core, screen))
    core.restart()
    val again = core.screen(ref)
    core.pass(2_000)
    assertEquals(listOf(c, a), photosShown(core, again))
    assertEquals(0, core.host.requestsFor(ASSET).size)
  }

  @Test
  fun queuedPhotosEditedOnAnotherDeviceAreTheHostsAndNeverThisDevicesCopyHoweverTheirMessageStarts() = runTest {
    val rig = rig()
    val core = rig.core
    val starts = listOf<(String, String) -> Unit>({ thread, _ -> core.world.complete(thread) }, core.world::promote)
    for ((index, start) in starts.withIndex()) {
      val ref = core.ref(index + 1)
      val thread = ref.threadId.value
      val screen = core.screen(ref)
      core.pass()
      core.world.ask(thread, emptyList())
      core.pass()
      val before = core.host.requestsFor(ASSET).size
      val own = rig.sendTwinPhotos(screen, 2, screen.model.composer, SendOffer.Queue).map { File(it.path) }
      val message = screen.model.queue.messages.single().messageId
      core.world.editImages(thread, message) { it.reversed() }
      start(thread, message)
      core.pass(2_000)
      val shown = photosShown(core, screen)
      assertEquals(listOf<Byte>(1, 0), shown.map { it.readBytes().first() })
      assertTrue(shown.none { it in own })
      assertEquals(before + 2, core.host.requestsFor(ASSET).size)
    }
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
    val written = core.core.newThread().run {
      attach(rig.picked(rig.prepared("draft.png")))
      core.pass()
      close()
      draft
    }
    core.driver.failEvery = { sql -> IOException("busy").takeIf { sql.startsWith(READ_TRAY) } }
    core.restart()
    core.pass()
    val screen = core.screen(core.ref(1))
    val launch = core.core.newThread(written)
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
  fun aStartedThreadNeverTurnsBackIntoADraftWhileStorageKeepsFailingToMoveItsImages() = runTest {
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
    assertIs<UnsentState.Started>(core.core.unsent.value.single().state)
    core.driver.failEvery = null
    core.pass(60_000)
    assertEquals(emptyList(), core.core.unsent.value)
    core.restart()
    core.pass()
    assertEquals(emptyList(), core.core.unsent.value)
  }

  @Test
  fun anImageThatArrivedAfterTheDrawIsNotSentAndBecomesADraftOfItsOwn() = runTest {
    val rig = rig()
    val core = rig.core
    val handle = core.core.newThread()
    handle.attach(rig.picked(rig.prepared("sent.png")))
    core.pass()
    handle.edit("With a picture")
    core.pass()
    val drawn = handle.model.value
    handle.attach(rig.picked(rig.prepared("late.png")))
    core.pass()
    handle.start(drawn, "With a picture")
    core.until(handle) { it.phase is LaunchPhase.Started }
    core.pass(5_000)
    assertEquals(1, launchedAttachments(core.host.requestsFor(FakeWorld.LAUNCH).last().payload).size)
    val left = core.core.unsent.value.single()
    assertEquals(1, left.images)
    assertEquals(UnsentState.Draft, left.state)
    val rest = core.core.newThread(left.draft)
    core.pass()
    assertEquals("" to listOf("late.png"), rest.holds())
  }

  @Test
  fun aLaunchsImageStaysWithItsMessageWhenMovingItFailsOnce() = runTest {
    val rig = rig()
    val core = rig.core
    val handle = core.core.newThread()
    handle.attach(rig.picked(rig.prepared("sent.png")))
    core.pass()
    handle.edit("With a picture")
    core.pass()
    core.driver.failStatement = { sql -> IOException("disk full").takeIf { sql.startsWith("UPDATE images SET kind = ") } }
    handle.start(handle.model.value, "With a picture")
    core.until(handle) { it.phase is LaunchPhase.Started }
    core.pass(2_000)
    core.restart()
    core.pass()

    assertEquals(emptyList(), core.core.unsent.value)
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
    val fetched = File(rig.cache, ImageService.cacheName(env, core.addedAtMs(env), "fetched")).apply { writeBytes(ByteArray(8)) }
    val elsewhere = File(rig.cache, ImageService.cacheName(EnvironmentId("elsewhere"), 1, "fetched")).apply { writeBytes(ByteArray(8)) }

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

  private fun Rig.files(): List<String> = own.list()!!.sorted()

  /** One image in a composer of the host, one it was sent, and one waiting in the new-thread draft. */
  private suspend fun TestScope.rigHoldingImages(): Rig {
    val rig = rig()
    val core = rig.core
    val screen = core.screen(core.ref(1))
    core.pass()
    screen.handle.attach(rig.picked(rig.prepared("sent.png")))
    core.pass()
    assertNotNull(screen.handle.send("Look", screen.model.composer, screen.handle.images.value.images))
    core.pass(2_000)
    screen.handle.attach(rig.picked(rig.prepared("composer.png")))
    core.core.newThread().apply {
      attach(rig.picked(rig.prepared("draft.png")))
      close()
    }
    core.pass()
    screen.leave()
    assertEquals(6, rig.files().size)
    return rig
  }

  private val draftOnly = listOf("draft.png", "draft.png.thumb")

  @Test
  fun forgettingAHostDeletesItsImagesFromTheDiskEvenWhileItsCacheCannotBeCleared() = runTest {
    val rig = rigHoldingImages()
    rig.core.driver.failEvery = { sql -> if (sql.startsWith("DELETE FROM thread_")) IOException("disk says no") else null }
    assertEquals(ForgetResult.Unfinished, rig.core.core.forget(env))
    assertEquals(emptyList(), rig.core.core.environments.value)
    assertEquals(draftOnly, rig.files())
    rig.core.driver.failEvery = null
    assertEquals(ForgetResult.Forgotten, rig.core.core.forget(env))
  }

  @Test
  fun imagesAForgetCouldNotDeleteGoAtTheNextStart() = runTest {
    val rig = rigHoldingImages()
    val core = rig.core
    val disk = core.blobs
    core.blobs =
      object : Blobs by disk {
        override suspend fun delete(path: String): Boolean = false
      }
    core.restart()
    core.pass()
    assertEquals(ForgetResult.Unfinished, core.core.forget(env))
    assertEquals(6, rig.files().size)
    core.blobs = disk
    core.restart()
    core.pass()
    assertEquals(draftOnly, rig.files())
  }

  @Test
  fun aFolderThatCannotBeListedIsNotTakenForAnEmptyOne() = runTest {
    val folder = File(CoreRig(this).temp.dir, "unlisted").apply { writeBytes(ByteArray(1)) }
    val absent = File(folder.parentFile, "absent")
    val io = StandardTestDispatcher(testScheduler)
    assertFalse(FileBlobs({ error("no network") }, absent, folder, io = io).purge("env_"))
    assertFalse(FileBlobs({ error("no network") }, folder, absent, io = io).clear())
    assertTrue(FileBlobs({ error("no network") }, absent, absent, io = io).purge("env_"))
    assertTrue(FileBlobs({ error("no network") }, absent, absent, io = io).clear())
  }

  @Test
  fun aForgetCutOffRightAfterItsCommitStillDeletesTheImagesAtTheNextStart() = runTest {
    val rig = rigHoldingImages()
    val core = rig.core
    core.driver.afterCommit = { _, writes -> if (writes.any { it.startsWith("DELETE FROM registrations") }) core.disk.holding = true }
    val forgetting = backgroundScope.async { core.core.forget(env) }
    core.pass()
    assertFalse(forgetting.isCompleted)
    assertEquals(6, rig.files().size)
    core.driver.afterCommit = null
    core.restart()
    core.pass()
    assertEquals(emptyList(), core.core.environments.value)
    assertEquals(draftOnly, rig.files())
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

  private suspend fun Rig.aStoredDraft(): NewThreadHandle {
    val handle = core.core.newThread()
    handle.edit("Old words")
    handle.attach(picked(prepared("old.png")))
    core.pass(1_000)
    handle.close()
    core.restart()
    return core.core.newThread(handle.draft)
  }

  private fun NewThreadHandle.holds(): Pair<String, List<String>> = model.value.let { it.text to it.images.map { image -> image.name } }

  @Test
  fun aThrownDraftComesBackWholeAndIsGoneWithItsFilesOnceNobodyAsksForIt() = runTest {
    for (unreadable in listOf(false, true)) {
      val rig = rig()
      val core = rig.core
      val handle = rig.aStoredDraft()
      if (unreadable) {
        core.driver.failEvery = { sql -> IOException("busy").takeIf { sql.startsWith(READ_TRAY) } }
        core.pass(5_000)
        assertTrue(handle.model.value.imagesUnread)
        core.driver.failEvery = null
      }
      assertTrue(core.core.throwAway(handle.draft))
      handle.close()
      core.pass(5_000)
      assertEquals(emptyList(), core.core.unsent.value)
      core.core.bringBack(handle.draft)
      core.pass(60_000)
      assertEquals(listOf(handle.draft), core.core.unsent.value.map { it.draft })
      val back = core.core.newThread(handle.draft)
      core.pass(1_000)
      assertEquals("Old words" to listOf("old.png"), back.holds())
      back.close()

      assertTrue(core.core.throwAway(handle.draft))
      core.pass(20_000)
      assertEquals(emptyList(), rig.own.list()!!.toList())
      core.core.bringBack(handle.draft)
      core.restart()
      core.pass()
      assertEquals(emptyList(), core.core.unsent.value)
    }
  }

  @Test
  fun aDraftTheStoreCannotThrowAwayStaysWholeAndSaysSoUntilItCan() = runTest {
    val rig = rig()
    val core = rig.core
    val handle = rig.aStoredDraft()
    core.pass()
    handle.close()
    core.driver.failEvery = { sql -> IOException("disk full").takeIf { sql.startsWith("INSERT OR REPLACE INTO launch_drafts") } }
    core.core.throwAway(handle.draft)
    core.pass(20_000)
    val row = core.core.unsent.value.single()
    assertEquals(UnsentState.Failed(LaunchFailure.NotCleared, null) to "Old words", row.state to row.line)

    core.driver.failEvery = null
    core.core.throwAway(handle.draft)
    core.pass(20_000)
    core.restart()
    core.pass()
    assertEquals(emptyList(), core.core.unsent.value)
    assertEquals(emptyList(), rig.own.list()!!.toList())
  }

  @Test
  fun anAppKilledRightAfterThrowingADraftAwayComesBackWithAllOfItOrNoneOfIt() = runTest {
    for (landed in listOf(false, true)) {
      val rig = rig()
      val core = rig.core
      val handle = rig.aStoredDraft()
      core.pass()
      handle.close()
      core.pass()
      core.core.throwAway(handle.draft)
      if (landed) core.pass(100)
      core.kill()
      core.start()
      core.pass(1_000)
      assertEquals(if (landed) emptyList() else listOf("Old words" to 1), core.core.unsent.value.map { it.line to it.images })
      assertEquals(if (landed) 0 else 2, rig.own.list()!!.size)
    }
  }

  @Test
  fun aTapOfStartWhileTheDraftsImagesAreReadSendsNoneItHadNotShown() = runTest {
    val rig = rig()
    val core = rig.core
    val handle = rig.aStoredDraft()
    handle.start(handle.model.value, "Old words")
    core.pass(2_000)
    assertEquals(LaunchPhase.Failed(LaunchFailure.ImagesFound, null), handle.model.value.phase)
    assertEquals("Old words" to listOf("old.png"), handle.holds())
    assertEquals(0, core.host.requestsFor(FakeWorld.LAUNCH).size)
    core.driver.failEvery = { sql -> IOException("busy").takeIf { sql.startsWith(READ_TRAY) } }
    core.restart()
    val unread = core.core.newThread(handle.draft)
    unread.start(unread.model.value, "Old words")
    core.pass(5_000)
    assertEquals(LaunchPhase.Failed(LaunchFailure.ImagesUnread, null), unread.model.value.phase)
    assertEquals(0, core.host.requestsFor(FakeWorld.LAUNCH).size)
  }

  @Test
  fun storageThatNeverReadsADraftsPhotosIsAskedABitThenLeftAloneWhileTextStillGoesAndThePhotosWait() = runTest {
    val rig = rig()
    val core = rig.core
    val before = core.screen(core.ref(1))
    core.pass()
    before.handle.attach(rig.picked(rig.prepared("kept.png")))
    val written = core.core.newThread().run {
      attach(rig.picked(rig.prepared("draft.png")))
      core.pass()
      close()
      draft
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
    val launch = core.core.newThread(written)
    core.pass(3_600_000)
    assertTrue(reads < 20, "$reads reads")
    assertEquals(3, core.errors.size, "one for each time a draft was opened")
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
    core.pass()
    assertEquals(listOf("kept.png"), screen.handle.images.value.images.map { it.name })
    val waiting = core.core.newThread(core.core.unsent.value.single().draft)
    core.pass()
    assertEquals("" to listOf("draft.png"), waiting.holds())
  }

  private companion object {
    const val ASSET = "assets.createUrl"
    const val READ_TRAY = "SELECT id, name, mime, size, width, height, path, thumb FROM images WHERE kind = ?"
  }

  /** Every draft's text and images after the store settled. */
  private fun CoreRig.everything(): List<Pair<String, List<String>>> =
    core.unsent.value.map { row ->
      val handle = core.newThread(row.draft)
      pass(1_000)
      handle.holds().also { handle.close(); pass() }
    }

  @Test
  fun aShareOfElevenPhotosCutOffAnywhereEndsInExactlyOneOfEach() = runTest {
    val names = List(11) { "p$it.png" }
    for (stuck in listOf(0, 4, 9, 10)) {
      val rig = rig()
      val core = rig.core
      fun shared(gate: CompletableDeferred<Unit>?) = names.mapIndexed { index, name -> rig.prepared("${System.nanoTime()}-$name").copy(name = name).let { image -> ImageSource { if (index == stuck) gate?.await(); image } } }
      assertNotNull(core.core.share("share-1", "Look", shared(CompletableDeferred())))
      core.pass(1_000)
      core.kill()
      core.start()
      core.pass(1_000)
      assertNotNull(core.core.share("share-1", "Look", shared(null)))
      core.pass(2_000)
      val held = core.everything()
      assertEquals(listOf("Look"), held.map { it.first }.filter { it.isNotEmpty() }, "stuck at $stuck")
      assertEquals(names.sorted(), held.flatMap { it.second }.sorted(), "stuck at $stuck")
    }
  }

  @Test
  fun aSharedPhotoThatFailedIsTheOneTriedAgainAndNoOther() = runTest {
    val rig = rig()
    val core = rig.core
    fun source(name: String) = rig.prepared("${System.nanoTime()}-$name").copy(name = name).let { ImageSource { it } }
    val first = assertNotNull(core.core.share("share-1", "", listOf(ImageSource { throw IOException("no space left") }, source("second.png"))))
    core.pass(1_000)
    assertEquals(listOf(Intake(added = 1, noRoom = 0, notKept = 1, unusable = 0)), first.images.map { it.await() })
    core.restart()
    core.pass()
    assertNotNull(core.core.share("share-1", "", listOf(source("first.png"), source("second.png"))))
    core.pass(1_000)
    assertEquals(listOf("" to listOf("first.png", "second.png")), core.everything().map { it.first to it.second.sorted() })
  }

  @Test
  fun aPhotoSharedWhileTheDiskIsFullIsStoredOnceThereIsRoom() = runTest {
    val rig = rig()
    val core = rig.core
    fun photo() = rig.picked(rig.prepared())
    core.driver.failEvery = { sql -> IOException("disk full").takeIf { sql.startsWith("INSERT") } }
    val lost = assertNotNull(core.core.share("share-1", "", photo()))
    core.pass(1_000)
    assertEquals(listOf(1), lost.images.map { it.await().notKept })
    core.driver.failEvery = null
    assertNotNull(core.core.share("share-1", "", photo()))
    core.pass(1_000)
    assertEquals(listOf(1), core.everything().map { it.second.size })
  }

  @Test
  fun aSharedPhotoWaitsUntilTheWordsSharedWithItAreStored() = runTest {
    val rig = rig()
    val core = rig.core
    val written = core.core.newThread().run {
      edit("Mine")
      core.pass(1_000)
      close()
      draft
    }
    core.pass()
    fun photo() = rig.picked(rig.prepared())
    core.driver.failEvery = { sql -> IOException("disk full").takeIf { "launch_drafts" in sql && !sql.startsWith("SELECT") } }
    val lost = assertNotNull(core.core.share("share-1", "Look", photo(), into = written))
    core.pass(1_000)
    assertFalse(lost.saved)
    core.kill()
    core.driver.failEvery = null
    core.start()
    core.pass(1_000)
    assertNotNull(core.core.share("share-1", "Look", photo(), into = written))
    core.pass(1_000)
    val (text, photos) = core.everything().single()
    assertTrue("Mine" in text && "Look" in text, text)
    assertEquals(1, photos.size)
  }

  @Test
  fun aSharedPhotoTriedAgainWhileItsDraftIsThrownAwayIsStillThereForUndo() = runTest {
    val rig = rig()
    val core = rig.core
    var full = true
    fun photo() = rig.prepared("${System.nanoTime()}.png").let { image -> listOf(ImageSource { if (full) throw IOException("no space left") else image }) }
    val first = assertNotNull(core.core.share("share-1", "Look", photo()))
    core.pass(1_000)
    assertTrue(core.core.throwAway(first.draft))
    core.pass()
    assertFalse(assertNotNull(core.core.share("share-1", "Look", photo())).saved, "the photo is on no storage yet")
    core.core.bringBack(first.draft)
    full = false
    assertNotNull(core.core.share("share-1", "Look", photo()))
    core.pass(1_000)
    assertEquals(listOf("Look" to 1), core.everything().map { it.first to it.second.size })
  }

  @Test
  fun aSharedPhotoIsNotBroughtBackByAShareTheUserThrewAway() = runTest {
    val rig = rig()
    val core = rig.core
    val slow = CompletableDeferred<Unit>()
    val shared = assertNotNull(core.core.share("share-1", "Not this", listOf(ImageSource { slow.await(); null })))
    core.pass()
    assertTrue(core.core.throwAway(shared.draft))
    core.pass(20_000)
    slow.complete(Unit)
    assertNotNull(core.core.share("share-1", "Not this", rig.picked(rig.prepared())))
    core.pass(1_000)
    assertEquals(emptyList(), core.core.unsent.value)
  }
}
