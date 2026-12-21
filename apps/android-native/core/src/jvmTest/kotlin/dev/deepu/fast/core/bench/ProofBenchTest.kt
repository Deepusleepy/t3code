package dev.deepu.fast.core.bench

import dev.deepu.fast.core.auth.Proofs
import dev.deepu.fast.core.auth.SealedProofKeys
import dev.deepu.fast.core.auth.unpadded
import dev.deepu.fast.core.persist.MemoryVault
import java.util.UUID
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlinx.coroutines.runBlocking

class ProofBenchTest {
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
