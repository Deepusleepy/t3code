package dev.deepu.fast.core.bench

import androidx.sqlite.driver.bundled.BundledSQLiteDriver
import dev.deepu.fast.core.auth.Proofs
import dev.deepu.fast.core.auth.SealedProofKeys
import dev.deepu.fast.core.auth.unpadded
import dev.deepu.fast.core.persist.MemoryVault
import java.nio.file.Files
import java.util.UUID
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlinx.coroutines.runBlocking

class ProofBenchTest {
  @Test
  fun coldReconnectOverLanAndWan() = runBlocking {
    val dir = Files.createTempDirectory("fast-routes").toFile()
    try {
      SeededT3Server().use { server ->
        TcpShapingProxy(server.port).use { proxy ->
          val vault = MemoryVault()
          fun client() = BenchClient(BundledSQLiteDriver(), dir, vault, "http://127.0.0.1:${proxy.port}/pair#token=BENCHCODE", 0)
          client().use { it.seed(SeedPlan(emptyList(), emptyMap())) }
          for (profile in listOf(NetworkProfile.WifiLan, NetworkProfile.WanRelay)) {
            proxy.profile = profile
            val samples = List(5) {
              client().use { client ->
                server.resetStats()
                proxy.resetStats()
                val start = System.nanoTime()
                client.start()
                client.awaitOnline()
                val online = (System.nanoTime() - start) / 1000
                client.awaitLive()
                server.awaitIdle()
                val stats = server.stats()
                assertEquals(1L, stats.httpRequests)
                assertEquals(1L, stats.wsUpgrades)
                val wire = proxy.stats()
                online to wire.txWireBytes + wire.rxWireBytes
              }
            }
            println("Route ${profile.name} cold to online n=${samples.size} median=${samples.map { it.first }.sorted()[2]}us through shell idle median=${samples.map { it.second }.sorted()[2]}B TCP payload")
          }
        }
      }
    } finally {
      dir.deleteRecursively()
    }
  }

  @Test
  fun oneSocketUpgradeProofWithALoadedKey() = runBlocking {
    val keys = SealedProofKeys(MemoryVault())
    val proofs = Proofs(keys.create("benchmark"), System::currentTimeMillis) { UUID.randomUUID().toString() }
    val hash = unpadded.encode(keys.sha256("access".encodeToByteArray()))
    suspend fun sign() = proofs.sign("GET", "wss://desktop.example.test/ws?orchestrationProtocol=2", hash)
    repeat(300) { sign() }
    val sizes = HashSet<Int>()
    val samples = LongArray(1000) {
      val start = System.nanoTime()
      val result = sign()
      val elapsed = System.nanoTime() - start
      sizes.add(result.length)
      elapsed / 1000
    }.sortedArray()
    assertEquals(1, sizes.size)
    println("DPoP ES256 JVM n=${samples.size} p50=${samples[499]}us p95=${samples[949]}us proof=${sizes.single()}B")
  }
}
