package dev.deepu.fast.app.images

import dev.deepu.fast.core.present.AttachmentChip
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class ViewedImageTest {
  private fun chip(id: String, size: Long) = AttachmentChip(id, "image.jpg", "image/jpeg", isImage = true, sizeBytes = size)

  @Test
  fun theViewerFollowsItsImageAcrossARenameOrAMoveAndClosesWhenAnotherDeviceRemovesIt() {
    val sent = listOf(chip("local-a", 100), chip("local-b", 200))
    val landed = listOf(chip("t-a", 100), chip("t-b", 200))
    assertEquals(landed[1], viewedImage(landed, "local-b", sent))

    val moved = listOf(landed[1], landed[0])
    assertEquals(landed[0], viewedImage(moved, "t-a", landed))

    val removed = listOf(landed[1])
    assertNull(viewedImage(removed, "t-a", landed))
    assertNull(viewedImage(removed, "local-a", sent))
  }
}
