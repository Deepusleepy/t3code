package dev.deepu.fast.core.facts

import androidx.sqlite.driver.bundled.BundledSQLiteDriver
import dev.deepu.fast.core.EnvironmentId
import dev.deepu.fast.core.engine.ConfigDigest
import dev.deepu.fast.core.engine.WireSession
import dev.deepu.fast.core.lane.wire.HostConfig
import dev.deepu.fast.core.net.WireJson
import dev.deepu.fast.core.persist.CredentialRef
import dev.deepu.fast.core.persist.UserStore
import dev.deepu.fast.core.testing.Golden
import dev.deepu.fast.core.wire.JsonReader
import java.io.File
import java.lang.management.ManagementFactory
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

class FactsBenchTest {
  @Volatile private var sink = 0L
  private val mx = ManagementFactory.getThreadMXBean() as com.sun.management.ThreadMXBean

  private class Sample(val micros: Double, val bytes: Long)

  private inline fun measure(block: () -> Long): Sample {
    val id = Thread.currentThread().id
    val b0 = mx.getThreadAllocatedBytes(id)
    val t0 = System.nanoTime()
    sink = sink xor block()
    val micros = (System.nanoTime() - t0) / 1_000.0
    return Sample(micros, (mx.getThreadAllocatedBytes(id) - b0).coerceAtLeast(0L))
  }

  private inline fun samples(warmup: Int, rounds: Int, block: () -> Long): List<Sample> {
    repeat(warmup) { sink = sink xor block() }
    return List(rounds) { measure(block) }
  }

  private fun report(row: String, samples: List<Sample>, alloc: Boolean = true) {
    val times = samples.map { it.micros }.sorted()
    val bytes = samples.map { it.bytes }.sorted()
    val allocated = if (alloc) "  alloc p50 %8.1f KB".format(bytes[bytes.size / 2] / 1024.0) else ""
    println("row %-50s p50 %9.1f µs  p90 %9.1f µs%s  n=%d".format(row, times[times.size / 2], times[times.size * 9 / 10], allocated, samples.size))
  }

  private fun busyConfig(): String {
    val base = Golden.json("plain/HostConfig")
    val template = (base["providers"] as JsonArray)[0] as JsonObject
    val model = (template["models"] as JsonArray)[0] as JsonObject
    val providers =
      List(6) { p ->
        JsonObject(
          template +
            mapOf(
              "instanceId" to JsonPrimitive("provider-$p"),
              "models" to JsonArray(List(40) { m -> JsonObject(model + mapOf("slug" to JsonPrimitive("model-$p-$m"), "name" to JsonPrimitive("Model $p $m"), "isDefault" to JsonPrimitive(m == 0))) }),
              "skills" to JsonArray(List(60) { s -> JsonObject(mapOf("name" to JsonPrimitive("skill-$s"), "path" to JsonPrimitive("/Users/dev/.claude/skills/skill-$s/SKILL.md"), "description" to JsonPrimitive("Explains when skill $s applies, its steps and its limits in a few sentences."))) }),
              "slashCommands" to JsonArray(List(30) { c -> JsonObject(mapOf("name" to JsonPrimitive("cmd-$c"), "description" to JsonPrimitive("Runs command $c with the workspace in context."))) }),
            )
        )
      }
    return JsonObject(base + ("providers" to JsonArray(providers))).toString()
  }

  @Test
  fun factsAtColdStart() {
    val busy = busyConfig()
    val config = HostConfig.read(JsonReader(busy))
    val stored = StringBuilder(4096).also(config::write).toString()
    assertEquals(config, HostConfig.read(JsonReader(stored)))
    val env = EnvironmentId("env-bench")
    println("row facts-0 sizes: config reply ${busy.length / 1024} KB, stored facts ${stored.length / 1024} KB (${config.providers.size} providers, ${config.providers.sumOf { it.models.size }} models)")
    assertTrue(stored.length * 4 < busy.length)
    report("facts-1 second read of the config reply", samples(300, 300) { HostConfig.read(JsonReader(busy)).providers.size.toLong() })
    report("facts-1b socket readConfig (single pass)", samples(300, 300) { WireSession.readConfig(JsonReader(busy)).config!!.getOrThrow().providers.size.toLong() })
    report("facts-1c ConfigDigest on 106KB busyConfig", samples(300, 300) { ConfigDigest.ofConfigJson(busy)!!.length.toLong() })
    report("facts-2 stored facts to HostFacts, per host", samples(2_000, 1_000) { HostConfig.read(JsonReader(stored)).facts(env, null, live = false).providers.size.toLong() })
    for (hosts in listOf(1, 8)) {
      val bare = userDb(hosts, null)
      val withFacts = userDb(hosts, stored)
      report("facts-3 user.db open+startup, $hosts hosts, no facts", opens(bare, hosts), alloc = false)
      report("facts-3 user.db open+startup, $hosts hosts, facts", opens(withFacts, hosts), alloc = false)
    }
  }

  private fun opens(path: String, hosts: Int): List<Sample> =
    samples(30, 200) {
      runBlocking {
        val (store, startup) = UserStore.open(BundledSQLiteDriver(), path, Dispatchers.IO)
        store.close()
        assertEquals(hosts, startup.registrations.size)
        startup.facts.values.sumOf { it.length }.toLong()
      }
    }

  private fun userDb(hosts: Int, facts: String?): String {
    val dir = Files.createTempDirectory("facts-bench").toFile().also(File::deleteOnExit)
    val path = File(dir, "user.db").path
    runBlocking {
      val (store, _) = UserStore.open(BundledSQLiteDriver(), path, Dispatchers.IO)
      for (h in 0 until hosts) {
        val registration = store.commitRegistration(EnvironmentId("env-$h"), "Host $h", "http://host-$h.local:3773", "{}", CredentialRef("cred-$h"), 1L)
        if (facts != null) assertTrue(store.saveFactsAndConfigCache(registration.owner, facts, null))
      }
      store.close()
    }
    return path
  }
}
