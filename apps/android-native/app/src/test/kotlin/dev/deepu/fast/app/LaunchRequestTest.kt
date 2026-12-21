package dev.deepu.fast.app

import android.content.Intent
import android.text.SpannableString
import android.text.style.StyleSpan
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class LaunchRequestTest {
  private fun share(text: CharSequence): LaunchRequest = LaunchRequest.from(Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_TEXT, text), 1)

  @Test
  fun styledTextFromAnotherAppIsTakenAsPlainText() {
    val styled = SpannableString("Fix the login bug").apply { setSpan(StyleSpan(1), 0, 3, 0) }
    val request = share(styled)
    assertEquals("Fix the login bug", request.shared)
    assertFalse(request.sharedCut)
  }

  @Test
  fun aHugeShareIsCutAtIntakeAndSaysSo() {
    val request = share("a".repeat(LaunchRequest.SHARE_LIMIT - 1) + "\uD83D\uDE00" + "b".repeat(10_000))
    assertTrue(request.sharedCut)
    assertEquals(LaunchRequest.SHARE_LIMIT - 1, request.shared!!.length)
  }
}
