package dev.deepu.fast.app.data

import dev.deepu.fast.core.EnvironmentId
import dev.deepu.fast.core.auth.Credential
import dev.deepu.fast.core.auth.TokenBinding
import java.io.File
import java.io.IOException
import kotlin.io.path.createTempDirectory
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.test.runTest

class SealedCredentialStoreTest {
  private val dir = createTempDirectory("credentials").toFile()
  private val file = File(dir, "credentials.bin")
  private val sealer = ScriptedSealer()
  private val discarded = mutableListOf<UnusableCredentials>()

  private fun store() = SealedCredentialStore(file, sealer) { discarded += it }

  @AfterTest
  fun cleanUp() {
    dir.deleteRecursively()
  }

  @Test
  fun transientReadFailureKeepsCredentialsForTheNextRead() = runTest {
    store().save(credential("a"))
    val reopened = store()
    sealer.failNextOpen = IOException("keystore busy")

    assertFailsWith<IOException> { reopened.load(EnvironmentId("a")) }

    assertTrue(file.exists())
    assertFalse(sealer.keyDiscarded)
    assertEquals(credential("a"), reopened.load(EnvironmentId("a")))
    assertTrue(discarded.isEmpty())
  }

  @Test
  fun unusableMaterialIsDiscardedAndPairingCanSaveAgain() = runTest {
    store().save(credential("a"))
    val reopened = store()
    sealer.failNextOpen = UnusableCredentials(IllegalStateException("bad tag"))

    assertNull(reopened.load(EnvironmentId("a")))
    assertTrue(sealer.keyDiscarded)
    assertEquals(1, discarded.size)

    reopened.save(credential("b"))
    assertEquals(credential("b"), store().load(EnvironmentId("b")))
  }

  @Test
  fun failingKeyDeletionStillFinishesRecovery() = runTest {
    store().save(credential("a"))
    sealer.failNextOpen = UnusableCredentials(IllegalStateException("bad tag"))
    sealer.failDiscard = IllegalStateException("keystore unavailable")

    assertNull(store().load(EnvironmentId("a")))
    assertFalse(file.exists())
    assertEquals(listOf("keystore unavailable"), discarded.single().suppressed.map { it.message })
  }

  @Test
  fun undecodableOpenedBytesAreUnusable() = runTest {
    file.writeBytes(sealer.seal("not credentials".encodeToByteArray()))

    assertNull(store().load(EnvironmentId("a")))
    assertFalse(file.exists())
    assertTrue(sealer.keyDiscarded)
  }

  @Test
  fun failedPersistLeavesTheSavedCredentialsUnchanged() = runTest {
    val credentials = store()
    credentials.save(credential("a"))
    sealer.failNextSeal = IOException("disk full")

    assertFailsWith<IOException> { credentials.save(credential("b")) }

    assertNull(credentials.load(EnvironmentId("b")))
    assertEquals(credential("a"), credentials.load(EnvironmentId("a")))
  }

  private fun credential(id: String) = Credential(EnvironmentId(id), "http://$id.local", "token-$id", TokenBinding.Bearer, emptyList(), Long.MAX_VALUE)

  private class ScriptedSealer : CredentialSealer {
    var failNextOpen: Exception? = null
    var failNextSeal: Exception? = null
    var failDiscard: Exception? = null
    var keyDiscarded = false

    override fun seal(plain: ByteArray): ByteArray {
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
}
