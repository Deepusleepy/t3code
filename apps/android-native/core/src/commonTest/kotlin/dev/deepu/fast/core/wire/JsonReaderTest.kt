package dev.deepu.fast.core.wire

import dev.deepu.fast.core.domain.Timestamp
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

class JsonReaderTest {
  private object Keys : KeyTable() {
    val name = key("name")
    val count = key("count")
    val nested = key("nested")
  }

  @Test
  fun readsMembersInAnyOrderAndReportsNamesItDoesNotKnow() {
    val reader = JsonReader(""" { "count" : 3 , "future" : { "a" : [ 1 , "}" , { } ] } , "name" : "x" } """)
    reader.beginObject()
    assertEquals(Keys.count, reader.nextKey(Keys))
    assertEquals(3, reader.readInt())
    assertEquals(JsonReader.UNKNOWN, reader.nextKey(Keys))
    reader.skipValue()
    assertEquals(Keys.name, reader.nextKey(Keys))
    assertEquals("x", reader.readString())
    assertEquals(JsonReader.END, reader.nextKey(Keys))
    reader.expectEnd()
  }

  @Test
  fun decodesEscapesAndSurrogatePairs() {
    val reader = JsonReader(""""quote \" slash \\ \/ tab \t line \n \r \b \f \u00e9 \ud83d\ude00 raw \uD83D\uDE00"""")
    assertEquals("quote \" slash \\ / tab \t line \n \r \b \u000C \u00e9 \uD83D\uDE00 raw \uD83D\uDE00", reader.readString())
  }

  @Test
  fun readsNumbersBooleansAndNulls() {
    val reader = JsonReader("[0,-12,9007199254740991,3.0,2.5e2,true,false,null,\"s\"]")
    reader.beginArray()
    val longs = ArrayList<Long>()
    repeat(5) {
      assertTrue(reader.nextElement())
      assertTrue(reader.isNumber())
      longs.add(reader.readLong())
    }
    assertEquals(listOf(0L, -12L, 9007199254740991L, 3L, 250L), longs)
    assertTrue(reader.nextElement())
    assertTrue(reader.readBoolean())
    assertTrue(reader.nextElement())
    assertFalse(reader.readBoolean())
    assertTrue(reader.nextElement())
    assertTrue(reader.readNull())
    assertTrue(reader.nextElement())
    assertFalse(reader.readNull())
    assertNull(null as String?)
    assertEquals("s", reader.readStringOrNull())
    assertFalse(reader.nextElement())
  }

  @Test
  fun readsWithinBoundsOfALargerText() {
    val text = """[{"name":"a"},{"name":"b"}]"""
    val start = text.indexOf("{", 2)
    val reader = JsonReader(text, start, text.length - 1)
    reader.beginObject()
    assertEquals(Keys.name, reader.nextKey(Keys))
    assertEquals("b", reader.readString())
    assertEquals(JsonReader.END, reader.nextKey(Keys))
    reader.expectEnd()
  }

  @Test
  fun rawValueKeepsItsExactText() {
    val reader = JsonReader("""{"nested":{"a":[1,"]}"],"b":null},"name":"x"}""")
    reader.beginObject()
    assertEquals(Keys.nested, reader.nextKey(Keys))
    assertEquals("""{"a":[1,"]}"],"b":null}""", reader.readRaw())
    assertEquals(Keys.name, reader.nextKey(Keys))
  }

  @Test
  fun pooledStringsAreOneObject() {
    val pool = StringPool(64)
    val reader = JsonReader("""["thread-1","thread-1","thread-2"]""")
    reader.beginArray()
    reader.nextElement()
    val first = reader.readPooled(pool)
    reader.nextElement()
    val second = reader.readPooled(pool)
    reader.nextElement()
    val third = reader.readPooled(pool)
    assertSame(first, second)
    assertEquals("thread-2", third)
  }

  @Test
  fun timestampsParseToEpochMillisecondsAndNeverFault() {
    fun read(json: String): Timestamp = JsonReader(json).readTimestamp()
    assertEquals(1797321600000, read("\"2026-12-15T08:00:00.000Z\"").epochMs)
    assertEquals(1797321600123, read("\"2026-12-15T08:00:00.123456Z\"").epochMs)
    assertEquals(1797321600000, read("\"2026-12-15T08:00:00Z\"").epochMs)
    assertEquals(1797321600000, read("\"2026-12-15T10:00:00.000+02:00\"").epochMs)
    assertEquals(0, read("\"1970-01-01T00:00:00.000Z\"").epochMs)
    assertEquals(Timestamp.None, read("null"))
    assertFalse(read("null").isPresent)
    assertEquals(Timestamp.MALFORMED, read("\"yesterday\"").epochMs)
    assertEquals(Timestamp.MALFORMED, read("\"2026-13-45T99:00:00Z\"").epochMs)
    assertFalse(read("\"yesterday\"").isPresent)
  }

  @Test
  fun brokenTextFaultsWithItsPosition() {
    assertFailsWith<WireFault> { JsonReader("{\"name\":").apply { beginObject(); nextKey(Keys); readString() } }
    assertFailsWith<WireFault> { JsonReader("\"unterminated").readString() }
    assertFailsWith<WireFault> { JsonReader("[1,2").apply { beginArray(); nextElement(); skipValue(); nextElement(); skipValue(); nextElement() } }
    assertFailsWith<WireFault> { JsonReader("{} trailing").apply { skipValue(); expectEnd() } }
    assertFailsWith<WireFault> { JsonReader("tru").readBoolean() }
  }
  private fun drain(json: String) {
    val reader = JsonReader(json)
    reader.beginArray()
    var steps = 0
    while (reader.nextElement()) {
      reader.skipValue()
      check(++steps < 8) { "stalled at ${reader.pos}" }
    }
    reader.expectEnd()
  }

  @Test
  fun everyStepConsumesTextOrFaults() {
    assertFailsWith<WireFault> { drain("[1}") }
    assertFailsWith<WireFault> { drain("[1,}") }
    assertFailsWith<WireFault> { drain("[,]") }
    assertFailsWith<WireFault> { JsonReader("""{"name":}""").apply { beginObject(); nextKey(Keys); skipValue() } }
    assertFailsWith<WireFault> { JsonReader("""{"name":1]""").apply { beginObject(); nextKey(Keys); readInt(); nextKey(Keys) } }
  }

  @Test
  fun skippedContainersMustCloseWithTheirOwnBracket() {
    assertFailsWith<WireFault> { JsonReader("[{]}").skipValue() }
    assertFailsWith<WireFault> { JsonReader("""{"a":[1,2}}""").skipValue() }
    JsonReader("""{"a":[1,"]}",{"b":[]}]}""").apply {
      skipValue()
      expectEnd()
    }
  }

  @Test
  fun integersOutsideTheirRangeOrWithAFractionFault() {
    assertFailsWith<WireFault> { JsonReader("4294967296").readInt() }
    assertFailsWith<WireFault> { JsonReader("-2147483649").readInt() }
    assertFailsWith<WireFault> { JsonReader("99999999999999999999").readLong() }
    assertFailsWith<WireFault> { JsonReader("1.5").readLong() }
    assertFailsWith<WireFault> { JsonReader("1e400").readLong() }
    assertEquals(Int.MAX_VALUE, JsonReader("2147483647").readInt())
    assertEquals(Long.MIN_VALUE, JsonReader("-9223372036854775808").readLong())
  }
}
