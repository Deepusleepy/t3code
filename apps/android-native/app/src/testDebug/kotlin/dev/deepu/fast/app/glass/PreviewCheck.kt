package dev.deepu.fast.app.glass

import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Canvas
import android.os.Looper
import dev.deepu.fast.app.debug.VisualParityActivity
import java.io.File
import java.time.Duration
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], application = dev.deepu.fast.app.FastApp::class)
class PreviewCheck {
  @Test @Config(qualifiers = "w390dp-h844dp-xhdpi")
  fun regular() = render("regular")

  @Test @Config(qualifiers = "w320dp-h640dp-xhdpi")
  fun narrow() = render("narrow")

  private fun render(width: String) {
    val output = File("build/previews/glass").apply { mkdirs() }
    for (state in listOf("glass_lab", "chats_header", "thread_chrome", "scrolled_headers")) {
      for (mode in listOf("light", "dark")) {
        for (glass in listOf(true, false)) {
          val intent = Intent().putExtra("mode", mode).putExtra("glass", glass).putExtra("state", state)
          val test = Robolectric.buildActivity(VisualParityActivity::class.java, intent).setup()
          try {
            val view = test.get().window.decorView
            Shadows.shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(100))
            val image = Bitmap.createBitmap(view.width, view.height, Bitmap.Config.ARGB_8888)
            view.draw(Canvas(image))
            File(output, "$width-$state-$mode-$glass.png").outputStream().use {
              image.compress(Bitmap.CompressFormat.PNG, 100, it)
            }
          } finally {
            test.pause().stop().destroy()
          }
        }
      }
    }
  }
}
