package dev.deepu.fast.core.runtime

import dev.deepu.fast.core.EnvironmentId
import dev.deepu.fast.core.attach.ImageRef
import dev.deepu.fast.core.attach.PreparedImage
import dev.deepu.fast.core.fakehost.FakeAttachments
import dev.deepu.fast.core.fakehost.FakeWorld
import dev.deepu.fast.core.fakehost.Reply
import dev.deepu.fast.core.net.FileBlobs
import dev.deepu.fast.core.net.string
import dev.deepu.fast.core.newthread.LaunchPhase
import dev.deepu.fast.core.newthread.NewThreadHandle
import dev.deepu.fast.core.present.UserMessageRow
import java.io.File
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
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
  }

  private suspend fun TestScope.rig(uploads: Boolean = true): Rig {
    val core = CoreRig(this)
    core.world.attachments.enabled = uploads
    val rig = Rig(core)
    core.blobs = FileBlobs({ core.world.attachments.transport }, rig.own, rig.cache)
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

  private fun launchedAttachments(request: JsonObject): List<String> =
    ((request["initialMessage"] as JsonObject)["attachments"] as JsonArray).map { ((it as JsonObject)["id"] as JsonPrimitive).content }

  @Test
  fun anImageSentFromTheComposerReachesTheHostByteForByteAndAnotherDeviceFetchesTheSameBytes() = runTest {
    val rig = rig()
    val core = rig.core
    val screen = core.screen(core.ref(1))
    core.pass()
    val bytes = ByteArray(4_321) { (it % 251).toByte() }
    screen.handle.attach(rig.prepared("photo.png", bytes))
    core.pass()
    val shown = screen.handle.images.value
    assertEquals(listOf("photo.png"), shown.map { it.name })
    assertNotNull(screen.handle.send("", screen.model.composer, shown))
    core.pass(2_000)

    val stored = core.world.attachments.stored.values.single()
    assertContentEquals(bytes, stored.bytes)
    assertEquals(listOf(204), core.world.attachments.posts.map { it.second })
    val row = screen.model.rows.filterIsInstance<UserMessageRow>().last()
    assertEquals(listOf(stored.id), row.attachments.map { it.id })

    val elsewhere = async { core.core.imageFile(env, ImageRef("from-another-device", 0, stored.id)) }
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
    screen.handle.attach(rig.prepared())
    core.pass()
    val shown = screen.handle.images.value
    assertEquals(1, shown.size)
    assertNull(screen.handle.send("Look", screen.model.composer, shown))
    core.pass(2_000)
    assertEquals(shown, screen.handle.images.value)
    assertEquals(emptyList(), core.host.requestsFor(FakeAttachments.MINT))
    assertTrue(core.world.ledger.texts().none { it == "Look" })
  }

  @Test
  fun imagesSharedWhileALaunchIsLockedAreKeptAndJoinTheNextDraft() = runTest {
    val rig = rig()
    val core = rig.core
    core.world.launchScript = { request ->
      Reply.Fail(
        JsonObject(
          mapOf(
            "_tag" to JsonPrimitive("OrchestrationV2ThreadLaunchError"), "commandId" to JsonPrimitive(request.payload.string("commandId")),
            "projectId" to JsonPrimitive(request.payload.string("projectId")), "message" to JsonPrimitive("Busy."),
          )
        )
      )
    }
    val handle = core.core.newThread()
    handle.attach(rig.prepared("first.png"))
    core.pass()
    handle.edit("With a picture")
    core.pass()
    handle.start(handle.model.value, "With a picture")
    core.until(handle) { it.locked && it.phase is LaunchPhase.Failed }
    assertTrue(handle.model.value.locked)

    val shared = rig.prepared("shared.png")
    core.core.newThread().apply {
      attach(shared)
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
  fun aResetRemovesEveryImageFileEvenOnesJustMade() = runTest {
    val rig = rig()
    val core = rig.core
    core.core.newThread().apply {
      attach(rig.prepared())
      close()
    }
    val screen = core.screen(core.ref(1))
    core.pass()
    screen.handle.attach(rig.prepared())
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
}
