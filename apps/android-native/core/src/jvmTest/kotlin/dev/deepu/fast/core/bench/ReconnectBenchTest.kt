package dev.deepu.fast.core.bench

import androidx.sqlite.driver.bundled.BundledSQLiteDriver
import dev.deepu.fast.core.EnvironmentId
import dev.deepu.fast.core.ThreadId
import dev.deepu.fast.core.ThreadRef
import dev.deepu.fast.core.engine.ConfigDigest
import dev.deepu.fast.core.net.bool
import dev.deepu.fast.core.net.string
import dev.deepu.fast.core.persist.MemoryVault
import dev.deepu.fast.core.testing.Golden
import java.io.File
import java.lang.management.ManagementFactory
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

class ReconnectBenchTest {
  private val threadMx = ManagementFactory.getThreadMXBean() as com.sun.management.ThreadMXBean

  private fun clientAllocBytes(): Long {
    if (!threadMx.isThreadAllocatedMemorySupported) return 0L
    val ids = threadMx.allThreadIds
    val infos = threadMx.getThreadInfo(ids, 0)
    val bytes = threadMx.getThreadAllocatedBytes(ids)
    var sum = 0L
    for (i in ids.indices) {
      val name = infos[i]?.threadName ?: continue
      if (NON_CLIENT.any(name::startsWith)) continue
      if (bytes[i] > 0L) sum += bytes[i]
    }
    return sum
  }

  private fun realisticConfig(envId: String, label: String, includeCatalogs: Boolean, compactProfiles: Boolean): JsonObject {
    val base = Golden.json("plain/HostConfig")
    val envObj = base["environment"] as JsonObject
    val updatedEnv =
      JsonObject(
        envObj +
          mapOf(
            "environmentId" to JsonPrimitive(envId),
            "label" to JsonPrimitive(label),
            "serverVersion" to JsonPrimitive("0.1.17"),
            "databaseMigration" to JsonPrimitive(42),
          )
      )
    val template = (base["providers"] as JsonArray)[0] as JsonObject
    val model = (template["models"] as JsonArray)[0] as JsonObject
    val optionDescriptors =
      JsonArray(
        listOf(
          JsonObject(
            mapOf(
              "id" to JsonPrimitive("reasoningEffort"),
              "label" to JsonPrimitive("Reasoning effort"),
              "values" to
                JsonArray(
                  listOf("low", "medium", "high", "xhigh").map { level ->
                    JsonObject(mapOf("value" to JsonPrimitive(level), "label" to JsonPrimitive(level)))
                  }
                ),
            )
          )
        )
      )
    val modelCaps =
      if (compactProfiles) JsonObject(mapOf("optionProfileId" to JsonPrimitive("p0")))
      else JsonObject(mapOf("optionDescriptors" to optionDescriptors))
    val providers =
      List(6) { p ->
        val extra =
          if (includeCatalogs) {
            mapOf(
              "skills" to JsonArray(List(60) { s -> JsonObject(mapOf("name" to JsonPrimitive("skill-$s"), "path" to JsonPrimitive("/Users/dev/.claude/skills/skill-$s/SKILL.md"), "description" to JsonPrimitive("Explains when skill $s applies, its steps and its limits in a few sentences."))) }),
              "slashCommands" to JsonArray(List(30) { c -> JsonObject(mapOf("name" to JsonPrimitive("cmd-$c"), "description" to JsonPrimitive("Runs command $c with the workspace in context."))) }),
            )
          } else {
            mapOf("catalogDigest" to JsonPrimitive("cat-digest-$p"), "skills" to JsonArray(emptyList()), "slashCommands" to JsonArray(emptyList()))
          }
        JsonObject(
          template +
            mapOf(
              "instanceId" to JsonPrimitive("provider-$p"),
              "models" to
                JsonArray(
                  List(40) { m ->
                    JsonObject(
                      model +
                        mapOf(
                          "slug" to JsonPrimitive("model-$p-$m"),
                          "name" to JsonPrimitive("Model $p $m"),
                          "isDefault" to JsonPrimitive(m == 0),
                          "capabilities" to modelCaps,
                        )
                    )
                  }
                ),
            ) + extra
        )
      }
    val extraTop = if (compactProfiles) mapOf("modelCapabilityProfiles" to JsonObject(mapOf("p0" to optionDescriptors))) else emptyMap()
    return JsonObject(base + mapOf("environment" to updatedEnv, "providers" to JsonArray(providers)) + extraTop)
  }

  private data class Sample(
    val liveMs: Double,
    val configRx: Long,
    val configDecoded: Long,
    val wireBytes: Long,
    val totalDecoded: Long,
    val sqlWrites: Long,
    val allocKb: Double,
  )

  private fun runColdRestart(
    server: SeededT3Server,
    proxy: TcpShapingProxy,
    sqlite: CountingSQLiteDriver,
    dir: File,
    vault: MemoryVault,
  ): Sample = runBlocking {
    proxy.awaitNoSockets()
    server.awaitIdle()
    proxy.resetStats()
    server.resetStats()
    sqlite.reset()
    val alloc0 = clientAllocBytes()
    val t0 = System.nanoTime()
    BenchClient(sqlite, dir, vault, "http://127.0.0.1:${proxy.port}/pair#token=BENCHCODE", 0).use { client ->
      client.start()
      client.awaitLive()
      val liveMs = (System.nanoTime() - t0) / 1e6
      server.awaitIdle()
      val host = server.stats()
      val wire = proxy.stats()
      val db = sqlite.stats()
      Sample(
        liveMs = liveMs,
        configRx = host.configRxBytes,
        configDecoded = host.configDecodedBytes,
        wireBytes = wire.rxWireBytes + wire.txWireBytes,
        totalDecoded = host.rawDecodedWsTxBytes + host.rawDecodedHttpTxBytes,
        sqlWrites = db.writeOps,
        allocKb = (clientAllocBytes() - alloc0).coerceAtLeast(0L) / 1024.0,
      )
    }
  }

  @Test
  fun realisticConfigColdRestartAndChangeReconnect() = runBlocking {
    val rounds = 5
    for (profile in listOf(NetworkProfile.WifiLan, NetworkProfile.WanRelay)) {
      val server = SeededT3Server(simulateHostLatency = false)
      val proxy = TcpShapingProxy(server.port, profile)
      val sqlite = CountingSQLiteDriver(BundledSQLiteDriver())
      val dirLegacy = Files.createTempDirectory("fast-reconn-legacy").toFile()
      val dirDigest = Files.createTempDirectory("fast-reconn-digest").toFile()
      val vaultLegacy = MemoryVault()
      val vaultDigest = MemoryVault()
      var label = "Studio Mac"
      fun fullConfig() = realisticConfig(server.environmentId, label, includeCatalogs = true, compactProfiles = false)
      fun compactSnapshotEvent(req: JsonObject): JsonObject {
        val omitCatalogs = req.bool("workspaceSnapshotsOnDemand") == true && req.bool("providerCatalogsOnDemand") == true && req.bool("providerCatalogDigests") == true
        val useProfiles = req.bool("modelCapabilityProfiles") == true
        val canonical = realisticConfig(server.environmentId, label, includeCatalogs = !omitCatalogs, compactProfiles = false)
        val digest = ConfigDigest.ofConfigJson(canonical.toString())
        val known = req.string("knownConfigDigest")
        if (known != null && known == digest) {
          return JsonObject(mapOf("version" to JsonPrimitive(1), "type" to JsonPrimitive("snapshotUnchanged")))
        }
        val wireCfg = realisticConfig(server.environmentId, label, includeCatalogs = !omitCatalogs, compactProfiles = useProfiles)
        return JsonObject(
          mapOf(
            "version" to JsonPrimitive(1),
            "type" to JsonPrimitive(if (useProfiles) "compactSnapshot" else "snapshot"),
            "config" to wireCfg,
          )
        )
      }
      try {
        server.customConfig = { fullConfig() }
        server.customConfigStream = { req -> compactSnapshotEvent(req) }

        val fullJsonBytes = fullConfig().toString().toByteArray(Charsets.UTF_8).size
        val compactColdJsonBytes = realisticConfig(server.environmentId, label, includeCatalogs = false, compactProfiles = true).toString().toByteArray(Charsets.UTF_8).size

        BenchClient(sqlite, dirDigest, vaultDigest, "http://127.0.0.1:${proxy.port}/pair#token=BENCHCODE", 0).use {
          it.seed(SeedPlan(emptyList(), emptyMap()))
        }
        server.customConfigStream = { JsonObject(mapOf("version" to JsonPrimitive(1), "type" to JsonPrimitive("snapshot"), "config" to fullConfig())) }
        BenchClient(sqlite, dirLegacy, vaultLegacy, "http://127.0.0.1:${proxy.port}/pair#token=BENCHCODE", 0).use {
          it.seed(SeedPlan(emptyList(), emptyMap()))
        }

        val legacySamples = ArrayList<Sample>(rounds)
        val digestSamples = ArrayList<Sample>(rounds)
        for (r in 0 until rounds) {
          if (r % 2 == 0) {
            server.customConfigStream = { JsonObject(mapOf("version" to JsonPrimitive(1), "type" to JsonPrimitive("snapshot"), "config" to fullConfig())) }
            legacySamples += runColdRestart(server, proxy, sqlite, dirLegacy, vaultLegacy)
            server.customConfigStream = { req -> compactSnapshotEvent(req) }
            digestSamples += runColdRestart(server, proxy, sqlite, dirDigest, vaultDigest)
          } else {
            server.customConfigStream = { req -> compactSnapshotEvent(req) }
            digestSamples += runColdRestart(server, proxy, sqlite, dirDigest, vaultDigest)
            server.customConfigStream = { JsonObject(mapOf("version" to JsonPrimitive(1), "type" to JsonPrimitive("snapshot"), "config" to fullConfig())) }
            legacySamples += runColdRestart(server, proxy, sqlite, dirLegacy, vaultLegacy)
          }
        }

        fun medDouble(list: List<Double>) = list.sorted()[list.size / 2]
        fun medLong(list: List<Long>) = list.sorted()[list.size / 2]
        val legLive = medDouble(legacySamples.map { it.liveMs })
        val digLive = medDouble(digestSamples.map { it.liveMs })
        val legCfgRx = medLong(legacySamples.map { it.configRx })
        val digCfgRx = medLong(digestSamples.map { it.configRx })
        val legCfgDec = medLong(legacySamples.map { it.configDecoded })
        val digCfgDec = medLong(digestSamples.map { it.configDecoded })
        val legWire = medLong(legacySamples.map { it.wireBytes })
        val digWire = medLong(digestSamples.map { it.wireBytes })
        val legAlloc = medDouble(legacySamples.map { it.allocKb })
        val digAlloc = medDouble(digestSamples.map { it.allocKb })
        val legWrites = medLong(legacySamples.map { it.sqlWrites })
        val digWrites = medLong(digestSamples.map { it.sqlWrites })

        server.customConfigStream = { req -> compactSnapshotEvent(req) }
        label = "Studio Mac Renamed"
        val changed = runColdRestart(server, proxy, sqlite, dirDigest, vaultDigest)
        val afterChange = runColdRestart(server, proxy, sqlite, dirDigest, vaultDigest)

        println(
          "realistic-config ${profile.name} (full=${fullJsonBytes / 1024}KB, compactCold=${compactColdJsonBytes / 1024}KB, n=$rounds): " +
            "live %.1fms -> %.1fms | configRx %dB -> %dB (%.1fx) | configDecoded %dB -> %dB (%.0fx) | wire %dB -> %dB (%.1fx) | alloc %.0fKB -> %.0fKB | sqlW %d -> %d | changedDecoded=%dB (sqlW=%d) -> nextDecoded=%dB (sqlW=%d)".format(
              legLive, digLive, legCfgRx, digCfgRx, legCfgRx.toDouble() / digCfgRx.coerceAtLeast(1L),
              legCfgDec, digCfgDec, legCfgDec.toDouble() / digCfgDec.coerceAtLeast(1L),
              legWire, digWire, legWire.toDouble() / digWire.coerceAtLeast(1L),
              legAlloc, digAlloc, legWrites, digWrites,
              changed.configDecoded, changed.sqlWrites, afterChange.configDecoded, afterChange.sqlWrites,
            )
        )
        assertTrue(digCfgDec * 100 < legCfgDec, "expected >=100x config decoded reduction, got $legCfgDec -> $digCfgDec")
        assertEquals(0L, digWrites, "unchanged cold restart must do 0 SQL writes")
        assertTrue(changed.configDecoded < fullJsonBytes / 3, "changed config should arrive as compactSnapshot (${changed.configDecoded}B vs ${fullJsonBytes}B)")
        assertEquals(1L, changed.sqlWrites, "changed config should persist facts+config_cache in 1 SQL write")
        assertEquals(digCfgDec, afterChange.configDecoded, "next restart after config change should hit snapshotUnchanged again")
        assertEquals(0L, afterChange.sqlWrites, "next restart after config change must do 0 SQL writes")
      } finally {
        proxy.close()
        server.close()
        dirLegacy.deleteRecursively()
        dirDigest.deleteRecursively()
      }
    }
  }

  private data class StaleReopenSample(
    val paintMs: Double,
    val liveMs: Double,
    val cpuMs: Double,
    val sqlMs: Double,
    val sqlReads: Long,
    val txBytes: Long,
    val rxBytes: Long,
    val allocKb: Double,
  )

  private fun processCpuNs(): Long {
    val os = ManagementFactory.getOperatingSystemMXBean()
    return (os as? com.sun.management.OperatingSystemMXBean)?.processCpuTime ?: 0L
  }

  @Test
  fun staleReopenUnprefetchedLongThread() = runBlocking {
    val warmup = 6
    val measured = 15
    for (profile in listOf(NetworkProfile.Loopback, NetworkProfile.WifiLan)) {
      val server = SeededT3Server(simulateHostLatency = false)
      val proxy = TcpShapingProxy(server.port, profile)
      val sqlite = CountingSQLiteDriver(BundledSQLiteDriver())
      val seededDir = Files.createTempDirectory("fast-stale-reopen-seed").toFile()
      val vault = MemoryVault()
      val target = ThreadRef(EnvironmentId(server.environmentId), ThreadId("t-long-3000"))
      val pairUrl = "http://127.0.0.1:${proxy.port}/pair#token=BENCHCODE"
      try {
        BenchClient(sqlite, seededDir, vault, pairUrl, 0).use { client ->
          client.seed(SeedPlan(listOf(target), emptyMap()))
        }
        server.mutateThread("t-long-3000", turns = 1, toolsPerTurn = 1, sentinel = "STALE_REOPEN_OK")

        val samples = ArrayList<StaleReopenSample>(measured)
        for (i in 0 until warmup + measured) {
          val repDir = Files.createTempDirectory("fast-stale-reopen-rep").toFile()
          try {
            seededDir.copyRecursively(repDir, overwrite = true)
            proxy.awaitNoSockets()
            server.awaitIdle()
            BenchClient(sqlite, repDir, vault, pairUrl, 0).use { client ->
              client.start()
              client.awaitLive()
              delay(100)
              proxy.resetStats()
              server.resetStats()
              sqlite.reset()
              val alloc0 = clientAllocBytes()
              val cpu0 = processCpuNs()
              val t0 = System.nanoTime()
              client.open(target)
              val paintMs = (System.nanoTime() - t0) / 1e6
              client.awaitThreadLive(target)
              client.awaitRow(target, "Completed analysis for STALE_REOPEN_OK")
              val liveMs = (System.nanoTime() - t0) / 1e6
              val cpuMs = (processCpuNs() - cpu0) / 1e6
              val allocKb = (clientAllocBytes() - alloc0).coerceAtLeast(0L) / 1024.0
              val wire = proxy.stats()
              val db = sqlite.stats()
              client.release(target)
              if (i >= warmup) {
                samples += StaleReopenSample(paintMs, liveMs, cpuMs, db.totalSqliteNs / 1e6, db.readQueries, wire.txWireBytes, wire.rxWireBytes, allocKb)
              }
            }
          } finally {
            repDir.deleteRecursively()
          }
        }
        val paints = samples.map { it.paintMs }.sorted()
        val lives = samples.map { it.liveMs }.sorted()
        val cpus = samples.map { it.cpuMs }.sorted()
        val sqls = samples.map { it.sqlMs }.sorted()
        val reads = samples.map { it.sqlReads }.sorted()
        val allocs = samples.map { it.allocKb }.sorted()
        val txs = samples.map { it.txBytes }.sorted()
        val rxs = samples.map { it.rxBytes }.sorted()
        val m = samples.size / 2
        println(
          "stale-reopen-3k ${profile.name} (n=$measured): " +
            "paint med=%.2fms (min=%.2f max=%.2f) | live med=%.2fms (min=%.2f max=%.2f) | cpu med=%.2fms | sql med=%.2fms (reads=%d) | tx=%dB rx=%dB | alloc=%.0fKB".format(
              paints[m], paints.first(), paints.last(),
              lives[m], lives.first(), lives.last(),
              cpus[m], sqls[m], reads[m], txs[m], rxs[m], allocs[m],
            )
        )
        assertTrue(samples.size == measured)
      } finally {
        proxy.close()
        server.awaitIdle()
        server.close()
        seededDir.deleteRecursively()
      }
    }
  }

  private companion object {
    val NON_CLIENT =
      listOf(
        "seeded-t3-", "shaping-proxy-", "proxy-read-", "proxy-write-", "bench-probe-",
        "GC ", "G1 ", "C1 ", "C2 ", "Compiler", "Reference Handler", "Finalizer",
        "Signal Dispatcher", "Notification Thread", "Common-Cleaner", "Service Thread",
        "Monitor Deflation", "Attach Listener", "Sweeper", "VM ",
      )
  }
}
