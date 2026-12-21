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
import dev.deepu.fast.core.persist.OperationId
import dev.deepu.fast.core.persist.Storage
import dev.deepu.fast.core.persist.TempStorage
import dev.deepu.fast.core.persist.pair
import dev.deepu.fast.core.wire.JsonReader
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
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

  private class Host : SessionPort {
    val tags = ArrayList<String>()
    private var minted = 0

    override val info: Deferred<ServerInfo> = CompletableDeferred()
    override val ended: Deferred<SessionLoss> = CompletableDeferred()
    override val commands: CommandPort = CommandPort { error("unused") }

    override fun subscribe(tag: String, payload: String, sink: StreamSink): StreamHandle = error("unused")

    override suspend fun <T> call(tag: String, payload: String, read: (JsonReader) -> T): T {
      tags += tag
      val reply =
        when (tag) {
          "attachments.createUploadUrl" -> {
            minted++
            """{"attachmentId":"pending-$minted","relativeUrl":"/api/attachments/upload/slot-$minted","expiresAt":1}"""
          }
          "assets.createUrl" -> """{"relativeUrl":"/api/assets/signed-${tags.size}"}"""
          else -> error("unexpected $tag")
        }
      return read(JsonReader(reply))
    }

    override suspend fun probe(timeoutMs: Long): Boolean = true

    override fun close() = Unit
  }

  private class Disk : Blobs {
    val files = HashSet<String>()
    val posts = ArrayList<String>()
    val gets = ArrayList<String>()
    var answers = ArrayDeque<() -> Int>()
    var fetched = CompletableDeferred<Unit>().also { it.complete(Unit) }

    override suspend fun upload(url: String, contentType: String, path: String, sizeBytes: Long): Int {
      posts += url
      return answers.removeFirstOrNull()?.invoke() ?: 204
    }

    override suspend fun download(url: String, name: String, maxBytes: Long): String? {
      gets += url
      fetched.await()
      return "cache/$name".also(files::add)
    }

    override suspend fun cached(name: String): String? = "cache/$name".takeIf { it in files }

    override suspend fun exists(path: String): Boolean = path in files

    override suspend fun delete(path: String): Boolean {
      files -= path
      return true
    }

    override suspend fun purge(prefix: String): Boolean {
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

  private inner class Rig(val test: TestScope, val storage: Storage, val disk: Disk = Disk()) {
    val host = Host()
    private var ids = 0
    val images = ImageService({ storage.user }, disk, { HostPort(kotlinx.coroutines.flow.MutableStateFlow(host), kotlinx.coroutines.flow.MutableStateFlow(LinkState.Online), {}) }, { "http://h" }, test.backgroundScope, { test.testScheduler.currentTime }, { "${++ids}" }, {})

    fun prepared(name: String): ImageSource {
      val path = "own/$name"
      disk.files += path
      disk.files += "$path.thumb"
      return ImageSource { PreparedImage(path, "$path.thumb", name, "image/png", 10, 4, 4) }
    }

    fun attach(slot: ImageSlot, name: String = "a.png"): LocalImage {
      images.take(listOf(prepared(name))) { slot }
      test.runCurrent()
      return images.tray(slot).value.images.last()
    }

    fun mints(): Int = host.tags.count { it == "attachments.createUploadUrl" }
  }

  private suspend fun TestScope.rig(): Rig {
    val storage = TempStorage().open(backgroundScope, StandardTestDispatcher(testScheduler))
    storage.pair("e1")
    return Rig(this, storage)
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
    val waiting = rig.images.tray(composer).value
    assertEquals(2, waiting.preparing)
    assertEquals(0, waiting.room)
    gate.complete(Unit)
    assertEquals(Intake(added = 2, noRoom = 3, notKept = 0, unusable = 0), intake.await())
    assertEquals(2, made)
    val held = rig.images.tray(composer).value
    assertEquals(ImageRules.MAX_PER_MESSAGE, held.images.size)
    assertEquals(0, held.preparing)
    assertEquals(listOf("p0.png", "p1.png"), held.images.takeLast(2).map { it.name })

    val first = held.images.first()
    rig.images.detach(composer, first.id)
    runCurrent()
    assertEquals(ImageRules.MAX_PER_MESSAGE - 1, rig.images.tray(composer).value.images.size)
    assertEquals(false, rig.disk.exists(first.path))
  }

  @Test
  fun anImageOverTheSizeLimitIsCountedAsUnreadableNotAsAFullMessageAndLeavesNoFiles() = runTest {
    val rig = rig()
    rig.disk.files += listOf("own/huge.png", "own/huge.png.thumb")
    val huge = ImageSource { PreparedImage("own/huge.png", "own/huge.png.thumb", "huge.png", "image/png", ImageRules.MAX_BYTES + 1, 4, 4) }
    assertEquals(Intake(added = 0, noRoom = 0, notKept = 0, unusable = 1), rig.images.take(listOf(huge)) { composer }.await())
    assertEquals(HeldImages.NONE, rig.images.tray(composer).value)
    assertEquals(emptySet(), rig.disk.files)
  }

  @Test
  fun aComposerOpenedAgainAfterARestartShowsTheImagesItHeld() = runTest {
    val before = rig()
    val image = before.attach(composer)
    val after = Rig(this, before.storage, before.disk)
    val tray = after.images.tray(composer)
    runCurrent()
    assertEquals(listOf(image), tray.value.images)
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
    assertEquals(emptyList(), rig.images.tray(composer).value.images)
    assertEquals(ImageFile(image.path, image.thumbPath), rig.images.file(env, ImageRef("m1", 0, "e1-claimed")))
    assertEquals(emptyList(), rig.disk.gets)

    rig.disk.fetched = CompletableDeferred()
    val asks = List(3) { async { rig.images.file(env, ImageRef("theirs", 0, "e1-other")) } }
    runCurrent()
    rig.disk.fetched.complete(Unit)
    val files = asks.map { it.await() }
    assertEquals(1, rig.disk.gets.size)
    assertEquals(setOf(ImageFile("cache/${ImageService.cacheName(env, 1_000, "e1-other")}", null)), files.toSet())
    assertNotNull(rig.images.file(env, ImageRef("theirs", 0, "e1-other")))
    assertEquals(1, rig.disk.gets.size)

    outbox.discard(dev.deepu.fast.core.outbox.Seen(OperationId("op"), outbox.receipts.first { OperationId("op") in it }.getValue(OperationId("op")).attempt)).await()
    assertNull(rig.storage.user.image(image.id))
    outbox.close()
  }
}
