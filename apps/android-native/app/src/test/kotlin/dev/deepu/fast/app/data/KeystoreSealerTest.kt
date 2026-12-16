package dev.deepu.fast.app.data

import android.security.keystore.KeyPermanentlyInvalidatedException
import dev.deepu.fast.core.persist.CredentialRef
import java.io.File
import java.security.ProviderException
import java.security.UnrecoverableKeyException
import javax.crypto.IllegalBlockSizeException
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import kotlin.io.path.createTempDirectory
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlinx.coroutines.test.runTest
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class KeystoreSealerTest {
  private class FailingKeys : SealingKeys {
    var key: SecretKey? = null
    var failure: Exception? = null
    var created = 0

    override fun existing(): SecretKey? {
      failure?.let { throw it }
      return key
    }

    override fun create(): SecretKey = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey().also { key = it; created++ }

    override fun discard() {
      key = null
    }
  }

  private val dir = createTempDirectory("sealer").toFile()
  private val file = File(dir, "vault.bin")
  private val keys = FailingKeys()
  private val discarded = mutableListOf<UnusableSecrets>()
  private val ref = CredentialRef("a")

  private fun vault() = SealedSecretVault(file, KeystoreSealer(keys)) { discarded += it }

  @AfterTest
  fun cleanUp() {
    dir.deleteRecursively()
  }

  @Test
  fun aProviderThatFailsToReachTheKeyKeepsTheFileForTheNextTry() = runTest {
    vault().write(ref, "secret")
    for (transient in listOf(UnrecoverableKeyException("keystore locked"), ProviderException("keystore daemon busy"), IllegalBlockSizeException("keystore error"))) {
      keys.failure = transient
      assertFailsWith(transient::class) { vault().read(ref) }
      assertTrue(file.exists(), "${transient::class.simpleName} must not delete the file")
      assertTrue(discarded.isEmpty(), "${transient::class.simpleName} is not permanent")
    }
    keys.failure = null
    assertEquals("secret", vault().read(ref))
    assertEquals(1, keys.created)
  }

  @Test
  fun anInvalidatedKeyAndAMissingKeyAreBothPermanent() = runTest {
    vault().write(ref, "secret")
    keys.failure = KeyPermanentlyInvalidatedException()
    assertEquals(null, vault().read(ref))
    assertFalse(file.exists())
    assertEquals(1, discarded.size)

    keys.failure = null
    vault().write(ref, "secret")
    keys.key = null
    val created = keys.created
    assertEquals(null, vault().read(ref))
    assertFalse(file.exists())
    assertEquals(2, discarded.size)
    assertEquals(created, keys.created, "opening never makes a key it could not have sealed with")
  }

  @Test
  fun aKeyThatRejectsTheSealIsPermanent() = runTest {
    vault().write(ref, "secret")
    keys.discard()
    keys.create()
    assertEquals(null, vault().read(ref))
    assertFalse(file.exists())
    assertEquals(1, discarded.size)
  }
}
