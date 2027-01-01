package dev.deepu.fast.app

import android.content.Intent
import android.net.Uri
import android.text.SpannableString
import android.text.style.StyleSpan
import dev.deepu.fast.core.EnvironmentId
import dev.deepu.fast.core.ThreadId
import dev.deepu.fast.core.ThreadRef
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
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
    assertEquals("Fix the login bug", request.share?.text)
    assertFalse(request.shareCut)
  }

  @Test
  fun reopeningTheAppFromRecentsDoesNotRunAnOldLinkAgain() {
    val link = Intent(Intent.ACTION_VIEW, Uri.parse("t3code://pair?pairingUrl=http%3A%2F%2Fhost%2Fpair%23token%3Dused"))
    assertEquals("http://host/pair#token=used", LaunchRequest.from(link, 1).pairingUrl)
    assertFalse("used" in LaunchRequest.from(link, 1).toString())
    val thread = link.data!!.buildUpon().authority("threads").path("x").build()
    assertNull(LaunchRequest.from(Intent(Intent.ACTION_VIEW, thread), 2).pairingUrl)
    assertNull(LaunchRequest.from(link.addFlags(Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY), 2).pairingUrl)
  }

  @Test
  fun theOfficialAppsThreadLinksOpenTheSameThreadHere() {
    val request = LaunchRequest.from(Intent(Intent.ACTION_VIEW, Uri.parse("t3code://threads/env%2Fa/thread%1F1")), 1)
    assertEquals(ThreadRef(EnvironmentId("env/a"), ThreadId("thread\u001F1")), request.thread)
  }

  @Test
  fun legacyPairingAndThreadToolLinksRemainUsable() {
    fun launch(route: String) = LaunchRequest.from(Intent(Intent.ACTION_VIEW, Uri.parse("t3code://$route")), 1)
    val pair = "pairingUrl=https%3A%2F%2Fexample.org%2Fpair%23token%3Dprivate"
    for (route in listOf("pair/", "connections/new/")) {
      assertEquals("https://example.org/pair#token=private", launch("$route?from=web&$pair&v=1").pairingUrl)
      assertNull(launch("$route?$pair&$pair").pairingUrl)
    }
    for (tool in listOf("app", "device", "apps/preview", "devices/phone")) {
      assertEquals(ThreadRef(EnvironmentId("env"), ThreadId("chat")), launch("threads/env/chat/$tool").thread)
    }
  }

  @Test
  fun documentStreamsStayInOrderWithoutDuplicatingClipDataOrReadingLocalFiles() {
    val pdf = Uri.parse("content://docs/report")
    val csv = Uri.parse("content://docs/totals")
    val single = Intent(Intent.ACTION_SEND).setType("application/pdf").putExtra(Intent.EXTRA_STREAM, pdf)
    assertEquals(listOf(pdf), LaunchRequest.from(single, 1).share?.images)
    val multiple = Intent(Intent.ACTION_SEND_MULTIPLE).setType("*/*")
      .putParcelableArrayListExtra(Intent.EXTRA_STREAM, arrayListOf(csv, pdf, Uri.parse("file:///private"), csv))
    assertEquals(listOf(csv, pdf), LaunchRequest.from(multiple, 2).share?.images)
    val clip = Intent(Intent.ACTION_SEND).setType("text/csv").apply { clipData = android.content.ClipData.newRawUri("file", csv) }
    assertEquals(listOf(csv), LaunchRequest.from(clip, 3).share?.images)
  }

  @Test
  fun aHugeShareIsCutAtIntakeAndSaysSo() {
    val request = share("a".repeat(LaunchRequest.SHARE_LIMIT - 1) + "\uD83D\uDE00" + "b".repeat(10_000))
    assertTrue(request.shareCut)
    assertEquals(LaunchRequest.SHARE_LIMIT - 1, request.share!!.text.length)
  }
}
