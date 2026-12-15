package dev.deepu.fast.core.wire

import dev.deepu.fast.core.domain.Seq
import dev.deepu.fast.core.domain.ShellStreamValue
import dev.deepu.fast.core.domain.ThreadStreamValue
import dev.deepu.fast.core.net.string
import dev.deepu.fast.core.testing.Golden
import dev.deepu.fast.core.testing.T1
import dev.deepu.fast.core.testing.shellValues
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertTrue
import kotlin.test.fail
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/**
 * JSON member order carries no meaning, so every committed fixture must decode to the same values in
 * any order of its members at every depth, and members the decoders do not read must change nothing.
 */
class KeyOrderTest {
  private enum class Stream { Thread, Shell, History }

  private class Sample(val name: String, val stream: Stream, val value: JsonObject)

  private sealed interface Outcome {
    data class Decoded(val values: List<Any>, val sequences: List<Long?>) : Outcome

    data class Faulted(val emitted: List<Any>) : Outcome
  }

  private val shellBase = (shellValues("shell/snapshot").single() as ShellStreamValue.Snapshot).threads["t1"]!!

  private val samples: List<Sample> =
    buildList {
      for (entry in Golden.manifest()) {
        val name = entry.string("name")!!
        val method = entry.string("method")
        when {
          name.startsWith("trace/") -> {
            val trace = Golden.json(name)
            add(Sample("$name snapshot", Stream.Thread, trace.getValue("snapshot") as JsonObject))
            add(Sample("$name expected", Stream.Thread, trace.getValue("expected") as JsonObject))
            (trace.getValue("steps") as JsonArray).forEachIndexed { index, step ->
              step as JsonObject
              (step["value"] as? JsonObject)?.let { add(Sample("$name step $index", Stream.Thread, it)) }
              ((step["history"] as? JsonObject)?.get("page") as? JsonObject)?.let { add(Sample("$name step $index page", Stream.History, it)) }
            }
          }
          name.startsWith("future/") ->
            (Golden.json(name).getValue("cases") as JsonArray).forEach { case ->
              case as JsonObject
              add(Sample("$name ${case.string("name")}", Stream.Thread, (case.getValue("values") as JsonArray).first() as JsonObject))
            }
          method == "GET history" -> add(Sample(name, Stream.History, Golden.json(name)))
          method != THREAD_METHOD && method != SHELL_METHOD -> Unit
          else -> {
            val stream = if (method == THREAD_METHOD) Stream.Thread else Stream.Shell
            val json = Golden.json(name)
            when {
              json.string("_tag") == "Chunk" -> Golden.values(name).forEachIndexed { index, value -> add(Sample("$name[$index]", stream, value)) }
              entry.string("direction") == "value" -> add(Sample(name, stream, json))
            }
          }
        }
      }
    }

  @Test
  fun everyFixtureDecodesTheSameInEveryMemberOrder() {
    assertTrue(samples.size > 250, "corpus has only ${samples.size} values")
    val started = System.nanoTime()
    var decodes = 0
    val failures = ArrayList<String>()
    for (sample in samples) {
      val canonical = decode(sample, sample.value)
      val variants = FIXED_ORDERS + maxOf(SEEDED_ORDERS, smallOrders(sample.value))
      for (variant in 0 until variants) {
        val order = Order(variant)
        val shuffled = order.apply(sample.value) as JsonObject
        decodes++
        val failure = mismatch(sample, canonical, decode(sample, shuffled)) ?: continue
        failures.add("$failure\n  seed $SEED variant $variant (${order.describe()}): ${shuffled.toString().take(2_000)}")
        break
      }
    }
    val millis = (System.nanoTime() - started) / 1_000_000
    println("key order: ${samples.size} values, $decodes shuffled decodes in $millis ms")
    assertNoFailures(failures)
  }

  @Test
  fun unreadMembersAndRealNamesAtTheWrongDepthChangeNothing() {
    val failures = ArrayList<String>()
    for (sample in samples) {
      val canonical = decode(sample, sample.value)
      for (placement in Placement.entries) {
        val decoyed = Decoys(placement).apply(sample.value, depth = 0, parent = null) as JsonObject
        val failure = mismatch(sample, canonical, decode(sample, decoyed)) ?: continue
        failures.add("$failure\n  decoys placed ${placement.name}: ${decoyed.toString().take(2_000)}")
        break
      }
    }
    assertNoFailures(failures)
  }

  @Test
  fun removingTheRealSequenceOrTagFaultsDespiteDecoys() {
    var removals = 0
    for (sample in samples) {
      if (sample.stream == Stream.History || decode(sample, sample.value) is Outcome.Faulted) continue
      for (placement in listOf(Placement.First, Placement.Last)) {
        val decoyed = Decoys(placement).apply(sample.value, depth = 0, parent = null) as JsonObject
        val broken = ArrayList<Pair<String, JsonObject>>()
        broken.add("kind" to JsonObject(decoyed - "kind"))
        if ("sequence" in decoyed) broken.add("sequence" to JsonObject(decoyed - "sequence"))
        val event = decoyed["event"] as? JsonObject
        if (event != null) {
          broken.add("event.type" to JsonObject(decoyed + ("event" to JsonObject(event - "type"))))
          val payload = event["payload"] as? JsonObject
          if (event.string("type") == "turn-item.updated" && payload != null && payload["type"] is JsonPrimitive && payload.string("type") != null) {
            broken.add("event.payload.type" to JsonObject(decoyed + ("event" to JsonObject(event + ("payload" to JsonObject(payload - "type"))))))
          }
        }
        for ((removed, value) in broken) {
          val outcome = decode(sample, value)
          if (outcome !is Outcome.Faulted || outcome.emitted.isNotEmpty()) fail("${sample.name} without its $removed decoded to $outcome: ${value.toString().take(4_000)}")
          removals++
        }
      }
    }
    assertTrue(removals > 400, "only $removals removals ran")
  }

  private fun assertNoFailures(failures: List<String>) {
    if (failures.isNotEmpty()) fail("${failures.size} values decoded differently:\n" + failures.take(12).joinToString("\n"))
  }

  /** Why [actual] differs from [expected], or null when it does not. */
  private fun mismatch(sample: Sample, expected: Outcome, actual: Outcome): String? {
    val marker = if (sample.stream == Stream.Thread) ThreadStreamValue.Synchronized else ShellStreamValue.Synchronized(Seq.None)
    return when {
      expected is Outcome.Faulted -> if (actual == expected) null else "${sample.name}: expected a fault after ${expected.emitted}, got $actual"
      actual !is Outcome.Decoded -> "${sample.name}: expected $expected, got $actual"
      actual.sequences != (expected as Outcome.Decoded).sequences -> "${sample.name}: sequences ${actual.sequences}, expected ${expected.sequences}"
      actual.values != expected.values -> "${sample.name}: values differ, expected ${expected.values.toString().take(600)}, got ${actual.values.toString().take(600)}"
      sample.stream != Stream.History && (actual.values.size != 2 || actual.values.last() != marker) -> "${sample.name}: emitted ${actual.values.size} values ending ${actual.values.lastOrNull()}"
      else -> null
    }
  }

  private fun decode(sample: Sample, value: JsonObject): Outcome {
    val emitted = ArrayList<Any>()
    val sequences = ArrayList<Long?>()
    try {
      when (sample.stream) {
        Stream.History -> emitted.add(ThreadStreamCodec(T1).decodeHistoryPage(value.toString()))
        Stream.Thread -> {
          val text = "[$value,$MARKER]"
          ThreadStreamCodec(T1).decodeValues(text, 0, text.length) {
            emitted.add(it)
            sequences.add(sequenceOf(it))
          }
        }
        Stream.Shell -> {
          val text = "[$value,$MARKER]"
          ShellStreamCodec().decodeValues(text, 0, text.length) {
            emitted.add(comparable(it))
            sequences.add(sequenceOf(it))
          }
        }
      }
    } catch (fault: WireFault) {
      return Outcome.Faulted(emitted)
    }
    return Outcome.Decoded(emitted, sequences)
  }

  private fun comparable(value: ShellStreamValue): Any =
    if (value is ShellStreamValue.ThreadPatched) listOf(value.sequence, value.location, value.threadId, value.patch.toString(), value.patch.applyTo(shellBase)) else value

  private fun sequenceOf(value: ThreadStreamValue): Long? =
    when (value) {
      is ThreadStreamValue.Snapshot -> value.state.cursor.value
      is ThreadStreamValue.Event -> value.sequence.value
      is ThreadStreamValue.UnknownEvent -> value.sequence.value
      is ThreadStreamValue.TextDelta -> value.sequence.value
      ThreadStreamValue.Synchronized -> null
    }

  private fun sequenceOf(value: ShellStreamValue): Long? =
    when (value) {
      is ShellStreamValue.Snapshot -> value.sequence.value
      is ShellStreamValue.ThreadUpdated -> value.sequence.value
      is ShellStreamValue.ThreadPatched -> value.sequence.value
      is ShellStreamValue.ThreadRemoved -> value.sequence.value
      is ShellStreamValue.ProjectUpdated -> value.sequence.value
      is ShellStreamValue.ProjectRemoved -> value.sequence.value
      is ShellStreamValue.Cursor -> value.sequence.value
      is ShellStreamValue.Synchronized -> value.through.value
      is ShellStreamValue.IdentityRefresh, ShellStreamValue.SnapshotRequired -> null
    }

  private fun smallOrders(element: JsonElement): Int =
    when (element) {
      is JsonObject -> maxOf(if (element.size <= EXHAUSTIVE_KEYS) factorial(element.size) else 1, element.entries.maxOfOrNull { (key, child) -> if (key in OPAQUE) 1 else smallOrders(child) } ?: 1)
      is JsonArray -> element.maxOfOrNull(::smallOrders) ?: 1
      else -> 1
    }

  /**
   * One member order for every object of a value. Orders 0 to 2 put each object's members reversed, tags
   * first and tags last. Later orders walk through every permutation of objects with at most
   * [EXHAUSTIVE_KEYS] members and take seeded shuffles of larger ones.
   */
  private class Order(private val variant: Int) {
    fun describe(): String =
      when (variant) {
        0 -> "reversed"
        1 -> "tags first"
        2 -> "tags last"
        else -> "permutation ${variant - FIXED_ORDERS} of small objects, seeded shuffle of large ones"
      }

    fun apply(element: JsonElement, path: String = "$"): JsonElement =
      when (element) {
        is JsonObject -> JsonObject(ordered(element.keys.toList(), path).associateWith { key -> if (key in OPAQUE) element.getValue(key) else apply(element.getValue(key), "$path.$key") })
        is JsonArray -> JsonArray(element.mapIndexed { index, child -> apply(child, "$path[$index]") })
        else -> element
      }

    private fun ordered(keys: List<String>, path: String): List<String> {
      val random = Random(SEED xor path.hashCode().toLong() xor (variant.toLong() shl 32))
      val tagged = TAGS.filter { it in keys }
      val rest = (keys - tagged.toSet()).shuffled(random)
      return when (variant) {
        0 -> keys.reversed()
        1 -> tagged + rest
        2 -> rest + tagged
        else ->
          if (keys.size <= EXHAUSTIVE_KEYS) permutation(keys, (variant - FIXED_ORDERS + (path.hashCode() and 0xFFFF)) % factorial(keys.size))
          else keys.shuffled(random)
      }
    }

    private fun permutation(keys: List<String>, index: Int): List<String> {
      val pool = keys.toMutableList()
      val out = ArrayList<String>(keys.size)
      var rest = index
      for (size in keys.size downTo 1) {
        val block = factorial(size - 1)
        out.add(pool.removeAt(rest / block))
        rest %= block
      }
      return out
    }
  }

  private enum class Placement { First, Middle, Last }

  /**
   * Adds members no decoder reads: nested objects, arrays and strings full of real names, and real
   * names at depths where they mean nothing (a sequence below the envelope, a kind inside an event,
   * a type on the envelope, a type and ids on rows).
   */
  private class Decoys(private val placement: Placement) {
    fun apply(element: JsonElement, depth: Int, parent: String?): JsonElement =
      when (element) {
        is JsonObject -> {
          val members = element.entries.map { (key, child) -> key to if (key in OPAQUE) child else apply(child, depth + 1, key) }
          val extra = ArrayList<Pair<String, JsonElement>>()
          extra.add("_decoy" to DECOY_OBJECT)
          extra.add("_decoys" to JsonArray(listOf(DECOY_OBJECT, JsonPrimitive(999), JsonNull, JsonPrimitive(true), JsonArray(emptyList()), JsonObject(emptyMap()))))
          extra.add("_text" to JsonPrimitive("\"kind\":\"event\",\"sequence\":999},{\\\"type\\\":[\"thread.deleted\""))
          if (depth > 0 && "sequence" !in element) extra.add("sequence" to JsonPrimitive(999))
          if (depth == 0 && "type" !in element) extra.add("type" to JsonPrimitive("thread.deleted"))
          if (parent == "event" && "kind" !in element) extra.add("kind" to JsonPrimitive("snapshot"))
          if ("sourceItemId" in element) {
            if ("type" !in element) extra.add("type" to JsonPrimitive("notification"))
            if ("ids" !in element) extra.add("ids" to JsonArray(listOf(JsonPrimitive("t9"))))
          }
          val at = when (placement) {
            Placement.First -> 0
            Placement.Middle -> members.size / 2
            Placement.Last -> members.size
          }
          JsonObject(LinkedHashMap<String, JsonElement>().apply { (members.take(at) + extra + members.drop(at)).forEach { (key, value) -> put(key, value) } })
        }
        is JsonArray -> JsonArray(element.map { apply(it, depth + 1, parent) })
        else -> element
      }
  }

  private companion object {
    const val THREAD_METHOD = "orchestration.subscribeThread"
    const val SHELL_METHOD = "orchestration.subscribeShell"
    const val MARKER = """{"kind":"synchronized"}"""
    const val SEED = 0x5EEDL
    const val FIXED_ORDERS = 3
    const val SEEDED_ORDERS = 24
    const val EXHAUSTIVE_KEYS = 5
    val TAGS = listOf("kind", "type", "ids", "compactShell", "turnItemsOmitLocalVisible")
    val OPAQUE = setOf("repositoryIdentity", "input", "questionAnswer")
    val DECOY_OBJECT =
      JsonObject(
        mapOf(
          "kind" to JsonPrimitive("snapshot"), "type" to JsonPrimitive("thread.deleted"), "sequence" to JsonPrimitive(999),
          "ids" to JsonArray(listOf(JsonPrimitive(0))), "event" to JsonObject(mapOf("type" to JsonPrimitive("future"))), "payload" to JsonObject(emptyMap()),
          "threadId" to JsonPrimitive("t9"), "compactShell" to JsonPrimitive(true), "text" to JsonPrimitive("q\"}{,[\\"),
        ),
      )

    fun factorial(n: Int): Int = (1..n).fold(1) { product, factor -> product * factor }
  }
}
