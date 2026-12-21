package dev.deepu.fast.app.theme

import org.junit.Assert.assertThrows
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class IconsTest {
  @Test
  fun unsupportedCommandsAndInvalidCoordinatesFailAtTheFirstBadToken() {
    for (path in listOf("M0 0Q", "M0 0L!", "M0 0Z1")) {
      assertThrows(IllegalArgumentException::class.java) { parseSvgPath(path) }
    }
  }
}
