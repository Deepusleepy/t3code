package dev.deepu.fast.core.attach

import dev.deepu.fast.core.wire.JsonReader
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class DocumentsTest {
  @Test
  fun onlyAdvertisedUploadsAreAllowedAndDirectLimitsAreClamped() {
    fun limits(fields: String) = readAttachmentLimits(JsonReader("""{"environment":{"capabilities":{$fields}},"providers":[]}"""))
    val images = limits(""""attachmentUploads":true""")
    assertTrue(images.images)
    assertNull(images.fileBytes)
    assertNull(limits(""""fileAttachments":{"maxUploadBytes":55}""").fileBytes)
    assertNull(AttachmentLimits(true, 0).fileBytes)
    assertEquals(50L * 1024 * 1024, limits(""""attachmentUploads":true,"fileAttachments":{"maxUploadBytes":2147483648}""").fileBytes)
    val files = limits(""""fileAttachments":{"maxUploadBytes":100},"attachmentUploads":true""")
    assertEquals(AttachmentLimits(true, 100), files)
    for (mime in listOf("text/csv", "text/plain", "application/json", "application/pdf", "application/zip", "audio/wav", "video/mp4")) {
      assertTrue(files.acceptsFile("file", mime, 100))
      assertFalse(files.acceptsFile("file", mime, 101))
      assertFalse(files.acceptsFile("file", mime, 0))
    }
    for (mime in listOf("image/jpeg", "image/unknown", "video/*", "bad", "text/plain\nextra")) assertFalse(files.acceptsFile("file", mime, 1))
    assertFalse(files.acceptsFile("../file", "text/plain", 10))
  }

  @Test
  fun filesHaveTheirOwnWireTypeAndDoNotSpendTheImageBudget() {
    val file = LocalImage("local-1", "demo.pdf", "application/pdf", 52428800, 0, 0, "data", "data")
    assertEquals("""{"type":"file","name":"demo.pdf","mimeType":"application/pdf","sizeBytes":52428800}""", fileUploadSlot.encode(file))
    val image = file.copy(mimeType = "image/png", sizeBytes = ImageRules.MAX_BYTES, width = 42, height = 42)
    assertTrue(ImageRules.fitsOneMessage(List(8) { image } + file))
    assertTrue(ImageRules.fitsOneMessage(List(8) { image } + listOf(file, file)))
    assertFalse(ImageRules.fitsOneMessage(listOf(file, file, file.copy(sizeBytes = 1))))
    assertFalse(ImageRules.fitsOneMessage(List(9) { image }))
  }
}
