package dev.deepu.fast.app.data

import dev.deepu.fast.core.persist.CredentialRef
import java.io.File
import java.io.IOException
import java.util.concurrent.CountDownLatch
import kotlin.io.path.createTempDirectory
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest

class SealedSecretVaultTest {
  private val dir = createTempDirectory("vault").toFile()
  private val file = File(dir, "vault.bin")
  private val sealer = ScriptedSealer()
  private val discarded = mutableListOf<UnusableSecrets>()
  private val a = CredentialRef("a")
  private val b = CredentialRef("b")

  private fun vault() = SealedSecretVault(file, sealer) { discarded += it }

  @AfterTest
  fun cleanUp() {
    dir.deleteRecursively()
  }

  @Test
  fun secretsOutliveTheProcessAndDeleteTakesOnlyItsOwn() = runTest {
    val vault = vault()
    vault.write(a, "secret-a")
    vault.write(b, "secret-b")
    vault.delete(a)

    val reopened = vault()
    assertNull(reopened.read(a))
    assertEquals("secret-b", reopened.read(b))
  }

  @Test
  fun transientReadFailureKeepsSecretsForTheNextRead() = runTest {
    vault().write(a, "secret-a")
    val reopened = vault()
    sealer.failNextOpen = IOException("keystore busy")

    assertFailsWith<IOException> { reopened.warm() }

    assertTrue(file.exists())
    assertFalse(sealer.keyDiscarded)
    assertEquals("secret-a", reopened.read(a))
    assertTrue(discarded.isEmpty())
  }

  @Test
  fun warmOpensTheFileOnceForEveryLaterRead() = runTest {
    vault().write(a, "secret-a")
    val reopened = vault()

    reopened.warm()
    sealer.failNextOpen = IOException("keystore busy")

    assertEquals("secret-a", reopened.read(a))
  }

  @Test
  fun unusableFileIsDiscardedAndPairingCanWriteAgain() = runTest {
    vault().write(a, "secret-a")
    val reopened = vault()
    sealer.failNextOpen = UnusableSecrets(IllegalStateException("bad tag"))

    assertNull(reopened.read(a))
    assertTrue(sealer.keyDiscarded)
    assertEquals(1, discarded.size)

    reopened.write(b, "secret-b")
    assertEquals("secret-b", vault().read(b))
  }

  @Test
  fun failingKeyDeletionStillFinishesRecovery() = runTest {
    vault().write(a, "secret-a")
    sealer.failNextOpen = UnusableSecrets(IllegalStateException("bad tag"))
    sealer.failDiscard = IllegalStateException("keystore unavailable")

    assertNull(vault().read(a))
    assertFalse(file.exists())
    assertEquals(listOf("keystore unavailable"), discarded.single().suppressed.map { it.message })
  }

  @Test
  fun undecodableOpenedBytesAreUnusable() = runTest {
    file.writeBytes(sealer.seal("not a vault".encodeToByteArray()))

    assertNull(vault().read(a))
    assertFalse(file.exists())
    assertTrue(sealer.keyDiscarded)
  }

  @Test
  fun failedPersistLeavesTheSavedSecretsUnchanged() = runTest {
    val vault = vault()
    vault.write(a, "secret-a")
    sealer.failNextSeal = IOException("disk full")

    assertFailsWith<IOException> { vault.write(b, "secret-b") }

    assertNull(vault.read(b))
    assertEquals("secret-a", vault.read(a))
    assertNull(vault().read(b))
  }

  @Test
  fun aWriteCalledOffHalfWayLeavesNothingItsDeleteCannotFind() = runTest {
    val vault = vault()
    vault.write(a, "secret-a")
    val sealing = CompletableDeferred<Unit>()
    val proceed = CountDownLatch(1)
    sealer.beforeSeal = {
      sealing.complete(Unit)
      proceed.await()
    }
    val writing = launch { vault.write(b, "secret-b") }
    sealing.await()
    writing.cancel()
    proceed.countDown()
    writing.join()
    sealer.beforeSeal = {}

    vault.delete(b)

    assertNull(vault().read(b))
    assertEquals("secret-a", vault().read(a))
  }

  @Test
  fun clearRemovesEverySecretAndTheKey() = runTest {
    val vault = vault()
    vault.write(a, "secret-a")

    vault.clear()

    assertFalse(file.exists())
    assertTrue(sealer.keyDiscarded)
    assertNull(vault.read(a))
    assertNull(vault().read(a))
    assertTrue(discarded.isEmpty())
  }
}

class ScriptedSealer : SecretSealer {
  var failNextOpen: Exception? = null
  var failNextSeal: Exception? = null
  var beforeSeal: () -> Unit = {}
  var failDiscard: Exception? = null
  var keyDiscarded = false

  override fun seal(plain: ByteArray): ByteArray {
    beforeSeal()
    failNextSeal?.let {
      failNextSeal = null
      throw it
    }
    return plain.reversedArray()
  }

  override fun open(sealed: ByteArray): ByteArray {
    failNextOpen?.let {
      failNextOpen = null
      throw it
    }
    return sealed.reversedArray()
  }

  override fun discardKey() {
    failDiscard?.let { throw it }
    keyDiscarded = true
  }
}
