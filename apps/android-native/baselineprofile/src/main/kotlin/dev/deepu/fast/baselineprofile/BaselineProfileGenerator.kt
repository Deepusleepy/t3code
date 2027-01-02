package dev.deepu.fast.baselineprofile

import android.content.Intent
import android.net.Uri
import androidx.benchmark.macro.junit4.BaselineProfileRule
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.uiautomator.By
import androidx.test.uiautomator.UiDevice
import androidx.test.uiautomator.Until
import java.net.Socket
import java.net.URI
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class BaselineProfileGenerator {
  @get:Rule val rule = BaselineProfileRule()

  @Test
  fun generateStartup() {
    val args = InstrumentationRegistry.getArguments()
    val pairingUrl = args.getString("pairingUrl")
    if (!pairingUrl.isNullOrBlank()) pairOnce(pairingUrl)

    rule.collect(
      packageName = PACKAGE_NAME,
      includeInStartupProfile = true,
      maxIterations = 5,
      stableIterations = 2,
    ) {
      killProcess()
      pressHome()
      startActivityAndWait()
      check(device.wait(Until.hasObject(By.desc("New thread")), 15_000)) { "Cold start did not reach HomeScreen" }
    }
  }

  @Test
  fun generate() {
    val args = InstrumentationRegistry.getArguments()
    val pairingUrl = args.getString("pairingUrl")
    val threadUri = args.getString("threadUri")
    val streamThreadUri = args.getString("streamThreadUri")
    val streamControlUrl = args.getString("streamControlUrl")
    val fakeClient = args.getString("client") == "fake"
    check(fakeClient || !streamControlUrl.isNullOrBlank()) {
      "A real client streams only through streamControlUrl; typing into the composer would send a real turn"
    }
    if (!pairingUrl.isNullOrBlank()) pairOnce(pairingUrl)

    rule.collect(
      packageName = PACKAGE_NAME,
      includeInStartupProfile = false,
      maxIterations = 5,
      stableIterations = 2,
    ) {
      killProcess()
      pressHome()
      startActivityAndWait()
      check(device.wait(Until.hasObject(By.desc("New thread")), 15_000)) { "Cold start did not reach HomeScreen" }
      Thread.sleep(500)

      swipeVertical(device, down = false)
      swipeVertical(device, down = true)

      if (!threadUri.isNullOrBlank()) {
        openDeepLink(threadUri)
      } else {
        val target =
          device.findObject(By.textContains("Long thread: sync audit"))
            ?: device.findObject(By.textContains("Fix scroll jump"))
        checkNotNull(target) { "No thread row found on HomeScreen" }.click()
      }

      check(device.wait(Until.hasObject(By.desc("Thread actions")), 15_000)) { "ThreadScreen did not open" }
      Thread.sleep(1_000)

      swipeVertical(device, down = true)
      swipeVertical(device, down = true)
      swipeVertical(device, down = false)

      if (!streamControlUrl.isNullOrBlank()) {
        if (!streamThreadUri.isNullOrBlank()) {
          openDeepLink(streamThreadUri)
          check(device.wait(Until.hasObject(By.desc("Thread actions")), 15_000)) { "Stream ThreadScreen did not open" }
          Thread.sleep(500)
        }
        triggerControlPost(streamControlUrl)
        Thread.sleep(4_000)
      } else {
        checkNotNull(device.findObject(By.text("Ask anything"))) { "Composer not found" }.click()
        Thread.sleep(300)
        device.executeShellCommand("input text profile")
        Thread.sleep(300)
        checkNotNull(device.findObject(By.desc("Send"))) { "Send not found" }.click()
        check(device.wait(Until.hasObject(By.desc("Stop")), 5_000)) { "Fake stream did not start" }
        check(device.wait(Until.gone(By.desc("Stop")), 30_000)) { "Fake stream did not complete" }
        Thread.sleep(500)
      }

      killProcess()
      startActivityAndWait()
      check(device.wait(Until.hasObject(By.desc("New thread")), 15_000)) { "Cold start did not reach HomeScreen" }
      device.findObject(By.desc("New thread")).click()
      check(device.wait(Until.hasObject(By.text("Ask anything")), 10_000)) { "New thread did not open" }
      Thread.sleep(500)
      device.pressBack()
      val keyboardTookBack = !device.wait(Until.hasObject(By.desc("Settings")), 2_000)
      if (keyboardTookBack) device.pressBack()
      check(device.wait(Until.hasObject(By.desc("Settings")), 10_000)) { "Back did not reach HomeScreen" }
      device.findObject(By.desc("Settings")).click()
      check(device.wait(Until.hasObject(By.text("Environments")), 10_000)) { "Settings did not open" }
      Thread.sleep(500)
      device.findObject(By.text("Environments")).click()
      check(device.wait(Until.hasObject(By.text("Connect a computer")), 10_000)) { "Environments did not open" }
      Thread.sleep(500)
      val hostRow =
        device.findObject(By.textContains("Connected"))
          ?: device.findObject(By.textContains("Offline"))
          ?: device.findObject(By.textContains(" · "))
      checkNotNull(hostRow) { "No host row in Settings" }.click()
      check(device.wait(Until.hasObject(By.text("Status & resources")), 10_000)) { "Host screen did not open" }
      Thread.sleep(500)
      device.pressBack()
      device.pressBack()
      device.pressBack()
    }
  }

  private fun pairOnce(pairingUrl: String) {
    val device = UiDevice.getInstance(InstrumentationRegistry.getInstrumentation())
    val context = InstrumentationRegistry.getInstrumentation().targetContext
    context.startActivity(checkNotNull(context.packageManager.getLaunchIntentForPackage(PACKAGE_NAME)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
    if (!device.wait(Until.hasObject(By.desc("New thread")), 5_000)) {
      openDeepLink("deepufast://connections/new?pairingUrl=${Uri.encode(pairingUrl)}")
      check(device.wait(Until.hasObject(By.desc("New thread")), 30_000)) { "Pairing did not reach HomeScreen" }
      Thread.sleep(1_000)
    }
    device.executeShellCommand("am force-stop $PACKAGE_NAME")
  }

  private fun openDeepLink(uri: String) {
    val intent = Intent(Intent.ACTION_VIEW, Uri.parse(uri)).setPackage(PACKAGE_NAME).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
    InstrumentationRegistry.getInstrumentation().targetContext.startActivity(intent)
  }

  private fun swipeVertical(device: UiDevice, down: Boolean) {
    val x = device.displayWidth / 2
    val top = (device.displayHeight * 0.25f).toInt()
    val bottom = (device.displayHeight * 0.75f).toInt()
    if (down) device.swipe(x, top, x, bottom, 12) else device.swipe(x, bottom, x, top, 12)
    Thread.sleep(350)
  }

  private fun triggerControlPost(url: String) {
    val parsed = URI(url)
    val path = parsed.rawPath + (parsed.rawQuery?.let { "?$it" } ?: "")
    Socket(parsed.host, parsed.port).use { socket ->
      socket.soTimeout = 10_000
      val out = socket.getOutputStream()
      out.write("POST $path HTTP/1.1\r\nHost: ${parsed.host}:${parsed.port}\r\nContent-Length: 0\r\nConnection: close\r\n\r\n".toByteArray())
      out.flush()
      val status = socket.getInputStream().bufferedReader().readLine().orEmpty()
      check(" 200" in status) { "Control POST failed: $status" }
    }
  }

  private companion object {
    const val PACKAGE_NAME = "dev.deepu.fast"
  }
}
