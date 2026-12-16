package dev.deepu.fast.core.present.derive

import dev.deepu.fast.core.domain.RawJson
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNull

class JsonTreeTest {
  @Test
  fun stringsReadTheSameWithAndWithoutEscapes() {
    val tree = assertIs<JsonTree.Obj>(JsonTree.parse(RawJson("""{"plain":"ls -la","escaped":"say \"hi\"\n\tAB","tail":"a\\","":""}""")))
    assertEquals("ls -la", tree.string("plain"))
    assertEquals("say \"hi\"\n\tAB", tree.string("escaped"))
    assertEquals("a\\", tree.string("tail"))
    assertEquals("", tree.string(""))
    assertNull(JsonTree.parse(RawJson("""{"open":"never closed""")))
  }
}
