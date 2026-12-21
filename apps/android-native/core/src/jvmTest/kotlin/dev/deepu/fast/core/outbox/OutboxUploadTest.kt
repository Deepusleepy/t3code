package dev.deepu.fast.core.outbox

import dev.deepu.fast.core.EnvironmentId
import dev.deepu.fast.core.Owner
import dev.deepu.fast.core.ThreadId
import dev.deepu.fast.core.net.WireJson
import dev.deepu.fast.core.persist.OperationId
import dev.deepu.fast.core.persist.Storage
import dev.deepu.fast.core.persist.TempStorage
import dev.deepu.fast.core.persist.pair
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

  private class Rig(val storage: Storage, val outbox: Outbox, val sent: MutableList<String>)

  private suspend fun TestScope.rig(uploader: Uploader, storage: Storage? = null): Rig {
    val opened = storage ?: TempStorage().open(backgroundScope, StandardTestDispatcher(testScheduler))
    val gen = opened.user.registration(env)?.owner?.gen ?: opened.pair("e1").owner.gen
    val outbox = Outbox.open(opened.hold(Owner(env, gen)), opened.user, backgroundScope, { testScheduler.currentTime }, {}, { _, _ -> GateAnswer.Go }, uploader = uploader)
    val sent = ArrayList<String>()
    outbox.connect(
      { payload ->
        sent += payload
        backgroundScope.async(start = CoroutineStart.UNDISPATCHED) { DispatchOutcome.Accepted }
      },
      1,
    )
    return Rig(opened, outbox, sent)
  }

  private suspend fun Outbox.message(text: String, revision: Long, attachments: List<AttachmentRef> = emptyList()): OperationId =
    (send(OperationId(freshId()), freshId(), MessageCommand(t1, text, attachments, SendMode.Auto), revision).await() as SubmitResult.Submitted).operation.id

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
    val withImage = rig.outbox.message("", 1, listOf(image))
    val after = rig.outbox.message("after", 2)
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
  fun aRefusedImageHoldsTheMessageNotSentUntilATapUploadsItAgain() = runTest {
    val outcomes = ArrayDeque(listOf(UploadOutcome.Refused("ImageMissing"), UploadOutcome.Uploaded(mapOf(image.id to uploaded))))
    val rig = rig({ _, _ -> outcomes.removeFirst() })
    val id = rig.outbox.message("look", 1, listOf(image))
    rig.outbox.awaitStatus(id, ReceiptStatus.NotSent)
    assertEquals(WaitReason.UploadFailed, rig.outbox.receipts.value.getValue(id).waitingOn)
    assertEquals(emptyList(), rig.sent)
    assertEquals(Reopened.Waiting, rig.outbox.retry(id, t1, 1).await())
    rig.outbox.awaitStatus(id, ReceiptStatus.Accepted)
    assertEquals(listOf(uploaded.id), attachmentIds(rig.sent.single()))
  }

  @Test
  fun anUploadThatCannotFinishNowIsTriedAgainOnItsOwn() = runTest {
    val outcomes = ArrayDeque(listOf(UploadOutcome.Later, UploadOutcome.Later, UploadOutcome.Uploaded(mapOf(image.id to uploaded))))
    val rig = rig({ _, _ -> outcomes.removeFirst() })
    val id = rig.outbox.message("look", 1, listOf(image))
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
    val id = before.outbox.message("look", 1, listOf(image))
    settle()
    before.outbox.close()
    val after = rig({ _, _ -> UploadOutcome.Uploaded(mapOf(image.id to uploaded)) }, before.storage)
    after.outbox.awaitStatus(id, ReceiptStatus.Accepted)
    assertEquals(emptyList(), before.sent)
    assertEquals(listOf(uploaded.id), attachmentIds(after.sent.single()))
  }
}
