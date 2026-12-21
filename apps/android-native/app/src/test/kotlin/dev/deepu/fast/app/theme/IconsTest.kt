package dev.deepu.fast.app.theme

import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class IconsTest {
  @Test
  fun everyShippedGlyphParses() {
    val glyphs = Glyphs::class.java.declaredFields.filter { it.type == Glyph::class.java }.map { it.isAccessible = true; it.name to it.get(Glyphs) as Glyph }
    assertTrue(glyphs.size >= 30)
    for ((name, glyph) in glyphs) assertFalse(name, glyph.path.isEmpty)
  }

  @Test
  fun unsupportedCommandsAndInvalidCoordinatesFailAtTheFirstBadToken() {
    for (path in listOf("M0 0Q", "M0 0L!", "M0 0Z1")) {
      assertThrows(IllegalArgumentException::class.java) { parseSvgPath(path) }
    }
  }
}
