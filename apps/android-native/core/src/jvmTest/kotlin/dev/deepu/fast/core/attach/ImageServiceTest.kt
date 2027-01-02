package dev.deepu.fast.core.attach

import dev.deepu.fast.core.EnvironmentId
import dev.deepu.fast.core.Owner
import dev.deepu.fast.core.ThreadId
import dev.deepu.fast.core.engine.LinkState
import dev.deepu.fast.core.engine.ServerInfo
import dev.deepu.fast.core.engine.SessionLoss
import dev.deepu.fast.core.engine.SessionPort
import dev.deepu.fast.core.engine.StreamHandle
import dev.deepu.fast.core.engine.StreamSink
import dev.deepu.fast.core.lane.HostPort
import dev.deepu.fast.core.net.Blobs
import dev.deepu.fast.core.net.TransportUnreachable
import dev.deepu.fast.core.outbox.AttachmentRef
import dev.deepu.fast.core.outbox.CommandPort
import dev.deepu.fast.core.outbox.GateAnswer
import dev.deepu.fast.core.outbox.MessageCommand
import dev.deepu.fast.core.outbox.Outbox
import dev.deepu.fast.core.outbox.SendMode
import dev.deepu.fast.core.outbox.SubmitResult
import dev.deepu.fast.core.outbox.UploadOutcome
import dev.deepu.fast.core.persist.CountingDriver
import dev.deepu.fast.core.persist.OperationId
import dev.deepu.fast.core.persist.Storage
import dev.deepu.fast.core.persist.StoredLaunchDraft
import dev.deepu.fast.core.persist.TempStorage
import dev.deepu.fast.core.persist.pair
import dev.deepu.fast.core.wire.JsonReader
import java.io.IOException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest

class ImageServiceTest {
  private val env = EnvironmentId("e1")
  private val thread = ThreadId("t1")
  private val composer = ImageSlot.Composer(env, thread)
  private val theirs = ImageRef("theirs", "e1-other", "photo.png", "image/png", 10)

  private class Host : SessionPort {
    val tags = ArrayList<String>()
    private var minted = 0
    var uploads = true

    override val info: Deferred<ServerInfo> = CompletableDeferred()
    override val ended: Deferred<SessionLoss> = CompletableDeferred()
    override val commands: CommandPort = CommandPort { error("unused") }
    override val heardAtMs = 0L

    override fun subscribe(tag: String, payload: String, sink: StreamSink): StreamHandle = error("unused")

    override suspend fun <T> call(tag: String, payload: String, read: (JsonReader) -> T): T {
      tags += tag
      val reply =
        when (tag) {
          "server.getConfig" -> """{"environment":{"capabilities":{"attachmentUploads":$uploads}}}"""
          "attachments.createUploadUrl" -> {
            minted++
            """{"attachmentId":"pending-$minted","relativeUrl":"/api/attachments/upload/slot-$minted","expiresAt":1}"""
          }
          "assets.createUrl" -> """{"relativeUrl":"/api/assets/signed-${tags.size}"}"""
          else -> error("unexpected $tag")
        }
      return read(JsonReader(reply))
    }

    override fun probe(): Deferred<Boolean> = CompletableDeferred(true)

    override fun close() = Unit
  }

  private class Disk : Blobs {
    val files = HashSet<String>()
    val posts = ArrayList<String>()
    val gets = ArrayList<String>()
    var answers = ArrayDeque<() -> Int>()
    var fetched = CompletableDeferred(Unit)
    var returned = CompletableDeferred(Unit)
    var purging = CompletableDeferred(Unit)

    override suspend fun upload(url: String, contentType: String, path: String, sizeBytes: Long): Int {
      posts += url
      return answers.removeFirstOrNull()?.invoke() ?: 204
    }

    override suspend fun download(url: String, maxBytes: Long): String? {
      gets += url
      fetched.await()
      val part = "cache/part-${gets.size}"
      files += part
      var returns = false
      try {
        returned.await()
        returns = true
      } finally {
        if (!returns) files -= part
      }
      return part
    }

    override suspend fun keep(path: String, name: String): String? {
      files -= path
      return "cache/$name".also(files::add)
    }

    override suspend fun cached(name: String): String? = "cache/$name".takeIf { it in files }

    override suspend fun exists(path: String): Boolean = path in files

    override suspend fun delete(path: String): Boolean {
      files -= path
      return true
    }

    override suspend fun purge(prefix: String): Boolean {
      purging.await()
      files.removeAll { it.startsWith("cache/$prefix") }
      return true
    }

    override suspend fun sweep(keep: Set<String>, olderThanMs: Long) {
      files.retainAll(keep)
    }

    override suspend fun clear(): Boolean {
      files.clear()
      return true
    }
  }

  private inner class Rig(val test: TestScope, val storage: Storage, val driver: CountingDriver, val disk: Disk = Disk()) {
    val host = Host()
    private var ids = 0
    private var files = 0
    val images = ImageService({ storage.user }, disk, { HostPort(kotlinx.coroutines.flow.MutableStateFlow(host), kotlinx.coroutines.flow.MutableStateFlow(LinkState.Online), {}) }, { "http://h" }, test.backgroundScope, { test.testScheduler.currentTime }, { "${++ids}" }, {})

    fun prepared(name: String, size: Long = 10): ImageSource {
      val path = "own/${++files}-$name"
      disk.files += path
      disk.files += "$path.thumb"
      return ImageSource { PreparedImage(path, "$path.thumb", name, "image/png", size, 4, 4) }
    }

    fun attach(slot: ImageSlot, name: String = "a.png", size: Long = 10): LocalImage {
      images.take(listOf(prepared(name, size))) { slot }
      test.runCurrent()
      return shown(slot).images.last()
    }

    fun shown(slot: ImageSlot): HeldImages {
      val hold = images.open(slot)
      test.runCurrent()
      return hold.images.value.also { hold.close() }
    }

    fun mints(): Int = host.tags.count { it == "attachments.createUploadUrl" }
  }

  private suspend fun TestScope.rig(): Rig {
    val driver = CountingDriver()
    val storage = TempStorage().open(backgroundScope, StandardTestDispatcher(testScheduler), driver = driver)
    storage.pair("e1")
    return Rig(this, storage, driver)
  }

  @Test
  fun excessDocumentsAreDiscardedBeforeTheyCanFillTheDraft() = runTest {
    val rig = rig()
    val limits = AttachmentLimits(true, AttachmentLimits.MAX_FILE_BYTES)
    val picks = List(3) { index ->
      val path = "own/$index.pdf"
      rig.disk.files += path
      DocumentSource(limits) { PreparedImage(path, path, "$index.pdf", "application/pdf", AttachmentLimits.MAX_FILE_BYTES, 0, 0) }
    }
    assertEquals(Intake(2, 0, 1, 0), rig.images.take(picks) { composer }.await())
    rig.storage.user.saveLaunchDraft(draft("draft"))
    val shared = picks.mapIndexed { index, source -> SharedImage("docs", index, source) }
    assertEquals(Intake(2, 0, 0, 1), rig.images.take(shared) { ImageSlot.Launch("draft") }.await())
    assertEquals(2, rig.shown(composer).images.size)
    assertEquals(setOf("own/0.pdf", "own/1.pdf"), rig.disk.files)
  }

  @Test
  fun switchingToAnUnopenedDraftDuringPreparationCountsItsStoredDocuments() = runTest {
    val rig = rig()
    val user = rig.storage.user
    repeat(2) { index ->
      val path = "own/$index.pdf"
      val document = LocalImage("stored-$index", "$index.pdf", "application/pdf", AttachmentLimits.MAX_FILE_BYTES, 0, 0, path, path)
      assertTrue(user.addImage(composer, document, 0))
    }
    var slot: ImageSlot = ImageSlot.Launch("start")
    val path = "own/extra.pdf"
    rig.disk.files += path
    val pick = DocumentSource(AttachmentLimits(true, AttachmentLimits.MAX_FILE_BYTES)) {
      slot = composer
      PreparedImage(path, path, "extra.pdf", "application/pdf", 1, 0, 0)
    }
    assertEquals(Intake(0, 0, 1, 0), rig.images.take(listOf(pick)) { slot }.await())
    assertEquals(2, user.images(composer).size)
    assertTrue(path !in rig.disk.files)
  }

  @Test
  fun aPhotoCannotUploadAfterTheHostWithdrawsSupport() = runTest {
    val rig = rig()
    val image = rig.attach(composer)
    rig.host.uploads = false
    assertIs<UploadOutcome.Refused>(rig.images.upload(env, listOf(image.id)))
    assertEquals(0, rig.mints())
    assertEquals(emptyList(), rig.disk.posts)
  }

  @Test
  fun aLostUploadReplyGoesAgainToTheSameSlotWithoutMintingAnother() = runTest {
    val rig = rig()
    val image = rig.attach(composer)
    rig.disk.answers += { throw TransportUnreachable("reset") }
    val outcome = assertIs<UploadOutcome.Uploaded>(rig.images.upload(env, listOf(image.id)))
    assertEquals("pending-1", outcome.refs.getValue(image.id).id)
    assertEquals(1, rig.mints())
    assertEquals(listOf("http://h/api/attachments/upload/slot-1", "http://h/api/attachments/upload/slot-1"), rig.disk.posts)
  }

  @Test
  fun anExpiredSlotWaitsAndTheNextTryMintsAFreshOne() = runTest {
    val rig = rig()
    val image = rig.attach(composer)
    rig.disk.answers += { 404 }
    assertEquals(UploadOutcome.Later, rig.images.upload(env, listOf(image.id)))
    val outcome = assertIs<UploadOutcome.Uploaded>(rig.images.upload(env, listOf(image.id)))
    assertEquals("pending-2", outcome.refs.getValue(image.id).id)
    assertEquals(2, rig.mints())
  }

  @Test
  fun anImageTheHostJustTookIsNotSentAgainButAnOldOneIs() = runTest {
    val rig = rig()
    val image = rig.attach(composer)
    rig.images.upload(env, listOf(image.id))
    val again = assertIs<UploadOutcome.Uploaded>(rig.images.upload(env, listOf(image.id)))
    assertEquals("pending-1", again.refs.getValue(image.id).id)
    assertEquals(1, rig.disk.posts.size)
    testScheduler.advanceTimeBy(ImageService.REUSE_MS)
    val later = assertIs<UploadOutcome.Uploaded>(rig.images.upload(env, listOf(image.id)))
    assertEquals("pending-2", later.refs.getValue(image.id).id)
    assertEquals(2, rig.disk.posts.size)
  }

  @Test
  fun anImageWhoseFileIsGoneOrThatTheHostRejectsIsRefused() = runTest {
    val rig = rig()
    val gone = rig.attach(composer, "gone.png")
    rig.disk.files -= gone.path
    assertEquals(UploadOutcome.Refused(ImageService.IMAGE_MISSING), rig.images.upload(env, listOf(gone.id)))
    val big = rig.attach(composer, "big.png")
    rig.disk.answers += { 413 }
    assertEquals(UploadOutcome.Refused("${ImageService.UPLOAD_STATUS}413"), rig.images.upload(env, listOf(big.id)))
  }

  @Test
  fun aPickTakesOnlyWhatFitsAsOneBatchSaysWhatItLeftOutAndHoldsSendWhileItPrepares() = runTest {
    val rig = rig()
    repeat(ImageRules.MAX_PER_MESSAGE - 2) { rig.attach(composer, "i$it.png") }
    val gate = CompletableDeferred<Unit>()
    var made = 0
    val picked = List(5) { index -> rig.prepared("p$index.png").let { source -> ImageSource { made++; gate.await(); source.prepare() } } }
    val intake = rig.images.take(picked) { composer }
    runCurrent()
    val waiting = rig.shown(composer)
    assertEquals(2, waiting.preparing)
    assertEquals(0, waiting.room)
    gate.complete(Unit)
    assertEquals(Intake(added = 2, noRoom = 3, notKept = 0, unusable = 0), intake.await())
    assertEquals(2, made)
    val held = rig.shown(composer)
    assertEquals(ImageRules.MAX_PER_MESSAGE, held.images.size)
    assertEquals(0, held.preparing)
    assertEquals(listOf("p0.png", "p1.png"), held.images.takeLast(2).map { it.name })

    val first = held.images.first()
    rig.images.detach(composer, first.id)
    runCurrent()
    assertEquals(ImageRules.MAX_PER_MESSAGE - 1, rig.shown(composer).images.size)
    assertEquals(false, rig.disk.exists(first.path))
  }

  @Test
  fun anImageOverTheSizeLimitIsCountedAsUnreadableNotAsAFullMessageAndLeavesNoFiles() = runTest {
    val rig = rig()
    rig.disk.files += listOf("own/huge.png", "own/huge.png.thumb")
    val huge = ImageSource { PreparedImage("own/huge.png", "own/huge.png.thumb", "huge.png", "image/png", ImageRules.MAX_BYTES + 1, 4, 4) }
    assertEquals(Intake(added = 0, noRoom = 0, notKept = 0, unusable = 1), rig.images.take(listOf(huge)) { composer }.await())
    assertEquals(HeldImages.NONE, rig.shown(composer))
    assertEquals(emptySet(), rig.disk.files)
  }

  @Test
  fun aSentMessageShowsItsImagesFromThisDevicesCopyAndOthersComeFromTheHostOnce() = runTest {
    val rig = rig()
    val image = rig.attach(composer)
    val gen = rig.storage.user.registration(env)!!.owner.gen
    val outbox = Outbox.open(rig.storage.hold(Owner(env, gen)), rig.storage.user, backgroundScope, { testScheduler.currentTime }, {}, { _, _ -> GateAnswer.Go })
    val ref = AttachmentRef(ImageRules.WIRE_TYPE, image.id, image.name, image.mimeType, image.sizeBytes)
    val sent = outbox.send(OperationId("op"), "m1", MessageCommand(thread, "", listOf(ref), SendMode.Auto), 1).await()
    assertIs<SubmitResult.Submitted>(sent)
    rig.images.settle(composer, listOf(image.id))
    runCurrent()
    assertEquals(emptyList(), rig.shown(composer).images)
    assertEquals(ImageFile(image.path, image.thumbPath), rig.images.file(env, ImageRef("m1", "e1-claimed", image.name, image.mimeType, image.sizeBytes, sentAs = 0)))
    assertEquals(emptyList(), rig.disk.gets)

    rig.disk.fetched = CompletableDeferred()
    val asks = List(3) { async { rig.images.file(env, theirs) } }
    runCurrent()
    rig.disk.fetched.complete(Unit)
    val files = asks.map { it.await() }
    assertEquals(1, rig.disk.gets.size)
    assertEquals(setOf(ImageFile("cache/${ImageService.cacheName(env, 1_000, "e1-other")}", null)), files.toSet())
    assertNotNull(rig.images.file(env, theirs))
    assertEquals(1, rig.disk.gets.size)

    outbox.discard(dev.deepu.fast.core.outbox.Seen(OperationId("op"), outbox.receipts.first { OperationId("op") in it }.getValue(OperationId("op")).attempt)).await()
    assertNull(rig.storage.user.image(image.id))
    outbox.close()
  }

  @Test
  fun aFetchedFileThatCannotBeShownIsFetchedAgainOnTheNextAsk() = runTest {
    val rig = rig()
    val bad = assertNotNull(rig.images.file(env, theirs))
    rig.images.unreadable(env, theirs)
    assertEquals(bad, rig.images.file(env, theirs))
    assertEquals(2, rig.disk.gets.size)
  }

  @Test
  fun anEmptyComposerNoLongerOnScreenLeavesNothingHeldAndOneWithImagesShowsThemAtOnceWhenOpenedAgain() = runTest {
    val rig = rig()
    val held = rig.images.traysHeld
    val glance = rig.images.open(ImageSlot.Composer(env, ThreadId("t2")))
    runCurrent()
    glance.close()
    assertEquals(held, rig.images.traysHeld)

    val screen = rig.images.open(composer)
    val image = rig.attach(composer)
    screen.close()
    runCurrent()
    val again = rig.images.open(composer)
    assertEquals(listOf(image), again.images.value.images)
    screen.close()
    assertEquals(listOf(image), again.images.value.images)
    rig.images.detach(composer, image.id)
    runCurrent()
    assertEquals(held + 1, rig.images.traysHeld)
    again.close()
    assertEquals(held, rig.images.traysHeld)
  }

  @Test
  fun aPhotoIsThisDevicesCopyOnlyWhileItsPlaceAsSentOrTheHostsIdProvesWhichOneItIs() = runTest {
    val rig = rig()
    val (a, b) = List(2) { rig.attach(composer, "image.jpg", 100) }
    val gen = rig.storage.user.registration(env)!!.owner.gen
    val outbox = Outbox.open(rig.storage.hold(Owner(env, gen)), rig.storage.user, backgroundScope, { testScheduler.currentTime }, {}, { _, _ -> GateAnswer.Go })
    val refs = listOf(a, b).map { AttachmentRef(ImageRules.WIRE_TYPE, it.id, it.name, it.mimeType, it.sizeBytes) }
    assertIs<SubmitResult.Submitted>(outbox.send(OperationId("op"), "m1", MessageCommand(thread, "", refs, SendMode.Queue), 1).await())
    rig.images.upload(env, listOf(a.id, b.id))
    suspend fun shown(id: String, sentAs: Int? = null) = rig.images.file(env, ImageRef("m1", id, "image.jpg", "image/png", 100, sentAs))?.path
    fun fetched(id: String) = "cache/${ImageService.cacheName(env, 1_000, id)}"

    assertEquals(fetched("h-b"), shown("h-b"), "edited before this device saw it")
    rig.images.unreadable(env, ImageRef("m1", "h-a", "image.jpg", "image/png", 100, sentAs = 0))
    assertEquals(a.path, shown("h-a", sentAs = 0), "a message still waiting to leave needs its photo")
    outbox.echoed(thread, "m1")
    runCurrent()
    assertEquals(listOf(a.path, b.path), listOf(shown("h-a", sentAs = 0), shown("h-b", sentAs = 1)))
    assertEquals(listOf(b.path, a.path), listOf(shown("h-b"), shown("h-a")), "reordered")
    assertEquals(listOf(fetched("h-c"), b.path), listOf(shown("h-c"), shown("h-b")), "the first one replaced")
    assertEquals(fetched("h-c"), shown("h-c", sentAs = 0), "a place whose photo is known takes no other")
    rig.storage.user.dropSentImage(env, ImageRef("m1", "h-a", "image.jpg", "image/png", 100))
    assertEquals(listOf(fetched("h-a"), b.path), listOf(shown("h-a", sentAs = 0), shown("h-b")), "the first one pruned")
    assertEquals(3, rig.disk.gets.size)
    outbox.close()
  }

  @Test
  fun droppingADraftTakesItsImagesAndNothingStillPreparingForItLandsLater() = runTest {
    val rig = rig()
    rig.storage.user.saveLaunchDraft(draft("d1"))
    rig.storage.user.saveLaunchDraft(draft("d2"))
    var here = true
    val launch = rig.images.launch("d1")
    val other = rig.images.launch("d2")
    launch.take(listOf(rig.prepared("seen.png")), { here }) {}
    other.take(listOf(rig.prepared("other.png")), { true }) {}
    val gate = CompletableDeferred<Unit>()
    val slow = rig.prepared("slow.png").let { source -> ImageSource { gate.await(); source.prepare() } }
    val preparing = launch.take(listOf(slow, rig.prepared("behind.png")), { here }) {}
    runCurrent()
    assertEquals(1 to 2, launch.tray.value.let { it.images.size to it.preparing })
    here = false
    launch.dropping { rig.storage.user.dropLaunchDraft("d1") }
    gate.complete(Unit)
    runCurrent()
    assertEquals(Intake.CLEARED, preparing.await())
    assertEquals(emptyList(), launch.tray.value.images)
    assertEquals(listOf("other.png"), other.tray.value.images.map { it.name })
    assertEquals(emptyList(), rig.storage.user.images(ImageSlot.Launch("d1")))
    assertEquals(emptyList(), rig.disk.files.filter { "seen" in it || "slow" in it })
  }

  private fun draft(id: String) =
    StoredLaunchDraft(id, null, null, false, null, null, null, null, null, null, "", "t-$id", "c-$id", "m-$id", null, needsHost = false, tried = false, thrown = false, touchedAtMs = 1)

  @Test
  fun nothingFetchedBeforeAForgetIsShownKeptOrReadByTheNextPairing() = runTest {
    val rig = rig()
    val finished = CompletableDeferred<Unit>()
    rig.disk.returned = finished
    val old = async { rig.images.file(env, theirs) }
    runCurrent()
    val leaving = CompletableDeferred<Unit>()
    rig.disk.returned = leaving
    val left = async { rig.images.file(env, theirs.copy(attachmentId = "e1-left")) }
    runCurrent()
    rig.disk.returned = CompletableDeferred(Unit)
    rig.disk.purging = CompletableDeferred()
    val forgetting = async { rig.images.forget(env) }
    runCurrent()
    leaving.complete(Unit)
    runCurrent()
    left.cancel()
    rig.disk.purging.complete(Unit)
    forgetting.await()
    runCurrent()

    val fresh = assertNotNull(rig.images.file(env, theirs))
    assertEquals(3, rig.disk.gets.size)
    finished.complete(Unit)
    assertNull(old.await())
    assertEquals(setOf(fresh.path), rig.disk.files)
  }

  @Test
  fun aPhotoIsKeptWhenTheDraftItMovesToCannotBeReadAndCountedAsNotKeptWithItsFilesGoneWhenItCannotBeStored() = runTest {
    val rig = rig()
    var open = true
    rig.driver.failEvery = { sql -> IOException("busy").takeIf { !open && sql.startsWith("SELECT id, name, mime, size, width, height, path, thumb FROM images WHERE kind = ?") } }
    val gate = CompletableDeferred<Unit>()
    val slow = rig.prepared("slow.png").let { source -> ImageSource { gate.await(); source.prepare() } }
    rig.storage.user.saveLaunchDraft(draft("d1"))
    rig.storage.user.saveLaunchDraft(draft("d2"))
    val intake = rig.images.take(listOf(slow)) { ImageSlot.Launch(if (open) "d1" else "d2") }
    runCurrent()
    open = false
    gate.complete(Unit)
    assertEquals(Intake(added = 1, noRoom = 0, notKept = 0, unusable = 0), intake.await())
    assertEquals(rig.disk.files, rig.storage.user.pruneImages(Long.MAX_VALUE).toSet())
    val launch = rig.images.launch("d1")
    assertEquals(0, launch.tray.value.preparing)

    val before = rig.disk.files.toSet()
    rig.driver.failEvery = { sql -> IOException("disk full").takeIf { sql.startsWith("INSERT INTO images(") } }
    assertEquals(Intake(added = 0, noRoom = 0, notKept = 1, unusable = 0), launch.take(listOf(rig.prepared("lost.png")), { true }) {}.await())
    assertEquals<Set<String>>(before, rig.disk.files)
  }

  @Test
  fun aPhotoOfASendThatWasNotStoredComesBackEvenWhenTheFirstReadFails() = runTest {
    val rig = rig()
    val image = rig.attach(composer)
    val screen = rig.images.open(composer)
    rig.images.hide(composer, listOf(image.id))
    assertEquals(emptyList(), screen.images.value.images)
    rig.driver.failStatement = { sql -> IOException("busy").takeIf { "FROM images" in sql } }
    rig.images.settle(composer, listOf(image.id))
    testScheduler.advanceTimeBy(5_000)
    assertEquals(HeldImages(listOf(image), 0), screen.images.value)
  }

  @Test
  fun liveHostFactsSkipServerGetConfigDuringUpload() = runTest {
    val driver = CountingDriver()
    val storage = TempStorage().open(backgroundScope, StandardTestDispatcher(testScheduler), driver = driver)
    storage.pair("e1")
    val host = Host()
    val disk = Disk()
    var ids = 0
    val images = ImageService(
      { storage.user },
      disk,
      { HostPort(kotlinx.coroutines.flow.MutableStateFlow(host), kotlinx.coroutines.flow.MutableStateFlow(LinkState.Online), {}) },
      { "http://h" },
      backgroundScope,
      { testScheduler.currentTime },
      { "${++ids}" },
      {},
      attachmentLimitsOf = { AttachmentLimits(true, AttachmentLimits.MAX_FILE_BYTES) },
    )
    disk.files += "own/1-shot.webp"
    disk.files += "own/1-shot.webp.thumb"
    images.take(listOf(ImageSource { PreparedImage("own/1-shot.webp", "own/1-shot.webp.thumb", "shot.webp", "image/webp", 12, 4, 4) })) { composer }
    runCurrent()
    val hold = images.open(composer)
    runCurrent()
    val id = hold.images.value.images.single().id
    hold.close()
    assertIs<UploadOutcome.Uploaded>(images.upload(env, listOf(id)))
    assertTrue("server.getConfig" !in host.tags)
    assertEquals(1, host.tags.count { it == "attachments.createUploadUrl" })
  }
}
