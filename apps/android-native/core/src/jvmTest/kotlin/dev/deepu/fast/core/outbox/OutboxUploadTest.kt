package dev.deepu.fast.core.outbox

import dev.deepu.fast.core.EnvironmentId
import dev.deepu.fast.core.Owner
import dev.deepu.fast.core.ThreadId
import dev.deepu.fast.core.attach.ImageSlot
import dev.deepu.fast.core.attach.LocalImage
import dev.deepu.fast.core.net.WireJson
import dev.deepu.fast.core.persist.CountingDriver
import dev.deepu.fast.core.persist.OperationId
import dev.deepu.fast.core.persist.Storage
import dev.deepu.fast.core.persist.TempStorage
import dev.deepu.fast.core.persist.pair
import kotlin.coroutines.cancellation.CancellationException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

class OutboxUploadTest {
  private val env = EnvironmentId("e1")
  private val t1 = ThreadId("t1")
  private val image = AttachmentRef("image", "local-a", "a.png", "image/png", 10)
  private val uploaded = AttachmentRef("image", "pending-a", "a.png", "image/png", 10)

  private class Rig(val files: TempStorage, val storage: Storage, val outbox: Outbox, val sent: MutableList<String>)

  private suspend fun TestScope.rig(uploader: Uploader, storage: Storage? = null, files: TempStorage = TempStorage()): Rig {
    val opened = storage ?: files.open(backgroundScope, StandardTestDispatcher(testScheduler))
    val gen = opened.user.registration(env)?.owner?.gen ?: opened.pair("e1").owner.gen
    val outbox = Outbox.openTimed(opened.hold(Owner(env, gen)), opened.user, backgroundScope, { 123L }, { testScheduler.currentTime }, {}, { _, _ -> GateAnswer.Go }, uploader = uploader)
    val sent = ArrayList<String>()
    outbox.connect(
      { payload ->
        sent += payload
        backgroundScope.async(start = CoroutineStart.UNDISPATCHED) { DispatchOutcome.Accepted() }
      },
      1,
    )
    return Rig(files, opened, outbox, sent)
  }

  private suspend fun Rig.message(text: String, revision: Long, attachments: List<AttachmentRef> = emptyList(), thread: ThreadId = t1): OperationId {
    for (ref in attachments) storage.user.addImage(ImageSlot.Composer(env, thread), LocalImage(ref.id, ref.name, ref.mimeType, ref.sizeBytes, 4, 4, "own/${ref.id}", "own/${ref.id}.thumb"), 0)
    return (outbox.send(OperationId(outbox.freshId()), outbox.freshId(), MessageCommand(thread, text, attachments, SendMode.Auto), revision).await() as SubmitResult.Submitted).operation.id
  }

  private suspend fun Outbox.awaitStatus(id: OperationId, status: ReceiptStatus) = withTimeout(60_000) { receipts.first { it[id]?.status == status } }

  private fun TestScope.settle() {
    testScheduler.advanceTimeBy(50)
    runCurrent()
  }

  private fun attachmentIds(payload: String): List<String> =
    (WireJson.parseToJsonElement(payload) as JsonObject).getValue("attachments").jsonArray.map { it.jsonObject.getValue("id").jsonPrimitive.content }

  private fun texts(sent: List<String>): List<String> = sent.map { (WireJson.parseToJsonElement(it) as JsonObject).getValue("text").jsonPrimitive.content }

  @Test
  fun aMessageLeavesOnlyOnceItsImagesAreOnTheHostAndNamesThemByTheHostsIds() = runTest {
    val upload = CompletableDeferred<UploadOutcome>()
    val asked = ArrayList<List<String>>()
    val rig = rig({ _, ids ->
      asked += ids
      upload.await()
    })
    val withImage = rig.message("", 1, listOf(image))
    val after = rig.message("after", 2)
    settle()
    assertEquals(WaitReason.Uploading, rig.outbox.receipts.value.getValue(withImage).waitingOn)
    assertEquals(emptyList(), rig.sent)
    upload.complete(UploadOutcome.Uploaded(mapOf(image.id to uploaded)))
    rig.outbox.awaitStatus(after, ReceiptStatus.Accepted)
    assertEquals(listOf(listOf(image.id)), asked)
    assertEquals(listOf("", "after"), texts(rig.sent))
    assertEquals(listOf(uploaded.id), attachmentIds(rig.sent.first()))
  }

  @Test
  fun aRefusedImageHoldsTheMessageNotSentUntilATapUploadsItAgainEvenAfterARestart() = runTest {
    val before = rig({ _, _ -> UploadOutcome.Refused("ImageMissing") })
    val id = before.message("look", 1, listOf(image))
    before.outbox.awaitStatus(id, ReceiptStatus.NotSent)
    assertEquals(WaitReason.UploadFailed, before.outbox.receipts.value.getValue(id).waitingOn)
    before.outbox.close()
    before.storage.close()

    var uploads = 0
    val after = rig({ _, _ -> UploadOutcome.Uploaded(mapOf(image.id to uploaded)).also { uploads++ } }, files = before.files)
    settle()
    testScheduler.advanceTimeBy(60_000)
    runCurrent()
    val restored = after.outbox.receipts.value.getValue(id)
    assertEquals(ReceiptStatus.NotSent, restored.status)
    assertEquals(WaitReason.UploadFailed, restored.waitingOn)
    assertEquals(0, uploads)
    assertEquals(emptyList(), before.sent + after.sent)

    assertEquals(Reopened.Waiting, after.outbox.retry(id, t1, 1).await())
    after.outbox.awaitStatus(id, ReceiptStatus.Accepted)
    assertEquals(1, uploads)
    assertEquals(listOf(uploaded.id), attachmentIds(after.sent.single()))
  }

  @Test
  fun aRefusalStorageCouldNotRecordIsShownOnlyOnceStoredSoARestartStillHoldsIt() = runTest {
    val driver = CountingDriver()
    val files = TempStorage()
    var refusals = 0
    val before = rig({ _, _ -> UploadOutcome.Refused("ImageMissing").also { refusals++ } }, files.open(backgroundScope, StandardTestDispatcher(testScheduler), driver = driver), files)
    driver.failStatement = { sql -> IllegalStateException("disk full").takeIf { sql.startsWith("UPDATE outbox SET upload_refused = 1") } }
    val id = before.message("look", 1, listOf(image))
    before.outbox.awaitStatus(id, ReceiptStatus.NotSent)
    assertEquals(2, refusals)
    before.outbox.close()
    before.storage.close()

    var uploads = 0
    val after = rig({ _, _ -> UploadOutcome.Uploaded(mapOf(image.id to uploaded)).also { uploads++ } }, files = files)
    settle()
    testScheduler.advanceTimeBy(60_000)
    runCurrent()
    assertEquals(ReceiptStatus.NotSent, after.outbox.receipts.value.getValue(id).status)
    assertEquals(0, uploads)
    assertEquals(emptyList(), before.sent + after.sent)
  }

  @Test
  fun discardingAMessageWhileItsImagesUploadStopsTheRestAndFreesTheUploadForOthers() = runTest {
    val firstPost = CompletableDeferred<UploadOutcome>()
    val asked = ArrayList<List<String>>()
    var stopped = false
    val rig = rig({ _, ids ->
      asked += ids
      if (asked.size > 1) return@rig UploadOutcome.Uploaded(ids.associateWith { uploaded.copy(id = "pending-$it") })
      try {
        firstPost.await()
      } catch (cancelled: CancellationException) {
        stopped = true
        throw cancelled
      }
    })
    val other = ThreadId("t2")
    val discarded = rig.message("", 1, listOf(image))
    settle()
    val next = rig.message("elsewhere", 1, listOf(image.copy(id = "local-b")), other)
    settle()
    assertEquals(1, asked.size)
    val seen = Seen(discarded, rig.outbox.receipts.value.getValue(discarded).attempt)
    assertEquals(true, rig.outbox.discard(seen).await())
    rig.outbox.awaitStatus(next, ReceiptStatus.Accepted)
    assertEquals(listOf(listOf(image.id), listOf("local-b")), asked)
    assertEquals(true, stopped)
    assertEquals(listOf("elsewhere"), texts(rig.sent))
  }

  @Test
  fun repeatedUploadFailuresStopUntilManualRetryAndKeepTheQueueInOrder() = runTest {
    var tries = 0
    val rig = rig({ _, _ -> if (++tries <= 6) UploadOutcome.Later else UploadOutcome.Uploaded(mapOf(image.id to uploaded)) })
    val first = rig.message("photo", 1, listOf(image))
    val second = rig.message("after", 2)
    rig.outbox.awaitStatus(first, ReceiptStatus.NotSent)
    testScheduler.advanceTimeBy(120_000)
    assertEquals(6, tries)
    assertEquals(WaitReason.UploadFailed, rig.outbox.receipts.value.getValue(second).waitingOn)
    assertEquals(emptyList(), rig.sent)
    rig.outbox.retry(first, t1, 1).await()
    rig.outbox.awaitStatus(second, ReceiptStatus.Accepted)
    assertEquals(listOf("photo", "after"), texts(rig.sent))
  }

  @Test
  fun anUploadThatCannotFinishNowIsTriedAgainOnItsOwn() = runTest {
    val outcomes = ArrayDeque(listOf(UploadOutcome.Later, UploadOutcome.Later, UploadOutcome.Uploaded(mapOf(image.id to uploaded))))
    val rig = rig({ _, _ -> outcomes.removeFirst() })
    val id = rig.message("look", 1, listOf(image))
    settle()
    assertEquals(emptyList(), rig.sent)
    testScheduler.advanceTimeBy(10_000)
    runCurrent()
    rig.outbox.awaitStatus(id, ReceiptStatus.Accepted)
    assertEquals(listOf(uploaded.id), attachmentIds(rig.sent.single()))
  }

  @Test
  fun anUploadCutShortByAKillResumesOnTheNextStartAndTheMessageLeavesOnce() = runTest {
    val before = rig({ _, _ -> awaitCancellation() })
    val id = before.message("look", 1, listOf(image))
    settle()
    before.outbox.close()
    val after = rig({ _, _ -> UploadOutcome.Uploaded(mapOf(image.id to uploaded)) }, before.storage)
    after.outbox.awaitStatus(id, ReceiptStatus.Accepted)
    assertEquals(emptyList(), before.sent)
    assertEquals(listOf(uploaded.id), attachmentIds(after.sent.single()))
  }
}
