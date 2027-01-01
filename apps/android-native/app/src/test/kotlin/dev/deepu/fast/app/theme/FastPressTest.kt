package dev.deepu.fast.app.theme

import android.graphics.Canvas
import androidx.activity.ComponentActivity
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.ui.draw.clip
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.unit.dp
import androidx.core.graphics.createBitmap
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class FastPressTest {
  @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

  @Test
  fun draggingWithinATargetCancelsItsInkAndSiblingsNeverFlash() {
    val targets = listOf(FastPress.Split, FastPress.Split, FastPress.Circle, FastPress.Row)
    compose.setContent {
      FastThemeProvider(dark = true) {
        Row(Modifier.background(Color.Black)) {
          Row(Modifier.clip(CircleShape)) {
            for (index in 0..1) Box(Modifier.size(60.dp, 48.dp).testTag("$index").fastClickable(targets[index]) {})
          }
          Box(Modifier.size(60.dp, 48.dp).testTag("2").fastClickable(FastPress.Circle) {},
            contentAlignment = androidx.compose.ui.Alignment.Center) { Box(Modifier.size(20.dp).background(Color.White)) }
          Box(Modifier.size(60.dp, 48.dp).testTag("3").fastClickable(FastPress.Row) {})
        }
      }
    }
    val nodes = targets.indices.map { compose.onNodeWithTag("$it") }
    val bounds = nodes.map { it.fetchSemanticsNode().boundsInWindow }
    fun pixels() = compose.runOnIdle {
      val view = compose.activity.window.decorView
      val image = createBitmap(view.width, view.height)
      view.draw(Canvas(image))
      bounds.map { rect ->
        val inset = rect.height * 0.06f
        listOf(rect.center, rect.topLeft + Offset(inset, inset), rect.topRight + Offset(-inset, inset)).map {
          image.getPixel(it.x.toInt(), it.y.toInt())
        }
      }
    }
    val idle = pixels()
    nodes.forEachIndexed { index, node ->
      node.performTouchInput { down(center) }
      val pressed = pixels()
      assertNotEquals(idle[index].first(), pressed[index].first())
      if (index == 2) org.junit.Assert.assertTrue(android.graphics.Color.red(pressed[index].first()) < 255)
      if (index == 1 || index == 3) assertNotEquals(idle[index][1], pressed[index][1])
      else assertEquals(idle[index][1], pressed[index][1])
      if (index == 0 || index == 3) assertNotEquals(idle[index].last(), pressed[index].last())
      else assertEquals(idle[index].last(), pressed[index].last())
      for (other in nodes.indices) if (other != index) assertEquals(idle[other], pressed[other])
      node.performTouchInput { moveTo(center + Offset(width * 0.3f, 0f)) }
      assertEquals(idle, pixels())
      node.performTouchInput { cancel() }
    }
  }
}
