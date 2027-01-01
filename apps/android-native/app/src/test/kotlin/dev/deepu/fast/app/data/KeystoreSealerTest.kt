package dev.deepu.fast.app.data

import android.security.keystore.KeyPermanentlyInvalidatedException
import dev.deepu.fast.core.auth.ProofKeyLost
import dev.deepu.fast.core.persist.CredentialRef
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.security.Key
import java.security.KeyPairGenerator
import java.security.KeyStore
import java.security.KeyStoreSpi
import java.security.Provider
import java.security.ProviderException
import java.security.Security
import java.security.UnrecoverableKeyException
import java.security.cert.Certificate
import java.util.Collections
import java.util.Date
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

  /** Answers as Android's own key store does. While it fails, [KeyStore.containsAlias] says no and only reading the key itself tells why. */
  private class PhoneKeyStore : Provider("AndroidKeyStore", 1.0, "") {
    val stored = HashMap<String, Key>()
    var failure: Throwable? = null

    init {
      putService(object : Service(this, "KeyStore", "AndroidKeyStore", "PhoneKeyStore", null, null) {
        override fun newInstance(parameter: Any?): Any = Spi()
      })
    }

    private inner class Spi : KeyStoreSpi() {
      override fun engineContainsAlias(alias: String) = failure == null && alias in stored
      override fun engineIsKeyEntry(alias: String) = engineContainsAlias(alias)
      override fun engineGetKey(alias: String, password: CharArray?): Key? {
        failure?.let { throw it }
        return stored[alias]
      }
      override fun engineGetEntry(alias: String, protection: KeyStore.ProtectionParameter?): KeyStore.Entry? =
        if (engineContainsAlias(alias)) (stored[alias] as? SecretKey)?.let(KeyStore::SecretKeyEntry) else null
      override fun engineDeleteEntry(alias: String) { stored.remove(alias) }
      override fun engineLoad(stream: InputStream?, password: CharArray?) = Unit
      override fun engineGetCertificate(alias: String): Certificate? = null
      override fun engineGetCertificateChain(alias: String): Array<Certificate>? = null
      override fun engineGetCreationDate(alias: String): Date? = null
      override fun engineIsCertificateEntry(alias: String) = false
      override fun engineGetCertificateAlias(certificate: Certificate): String? = null
      override fun engineAliases() = Collections.enumeration(stored.keys)
      override fun engineSize() = stored.size
      override fun engineSetKeyEntry(alias: String, key: Key, password: CharArray?, chain: Array<Certificate>?) = error("unused")
      override fun engineSetKeyEntry(alias: String, key: ByteArray, chain: Array<Certificate>?) = error("unused")
      override fun engineSetCertificateEntry(alias: String, certificate: Certificate) = error("unused")
      override fun engineStore(stream: OutputStream?, password: CharArray?) = error("unused")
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
  fun aKeyStoreThatCannotAnswerDoesNotLookLikeAKeyThatIsGone() = runTest {
    val phone = PhoneKeyStore()
    Security.addProvider(phone)
    try {
      phone.stored["fast.vault"] = keys.create()
      phone.stored["fast.dpop.a"] = KeyPairGenerator.getInstance("EC").generateKeyPair().private
      val vault = { SealedSecretVault(file, KeystoreSealer(AndroidKeystoreKeys("fast.vault"))) { discarded += it } }
      vault().write(ref, "secret")
      phone.failure = UnrecoverableKeyException("Failed to obtain information about key").initCause(IOException("busy"))
      assertFailsWith<UnrecoverableKeyException> { vault().read(ref) }
      assertFailsWith<UnrecoverableKeyException> { AndroidProofKeys().load("a") }
      phone.failure = null
      assertEquals("secret", vault().read(ref))
      assertTrue(discarded.isEmpty())
      phone.failure = UnrecoverableKeyException("Key permanently invalidated")
      assertFailsWith<ProofKeyLost> { AndroidProofKeys().load("a") }
      assertEquals(null, vault().read(ref))
      assertEquals(1, discarded.size)
      phone.failure = null
      phone.stored.clear()
      assertEquals(null, AndroidProofKeys().load("a"))
    } finally {
      Security.removeProvider(phone.name)
    }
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
  fun wrappedInvalidationRegeneratesOnceOnSealAndRequiresRecoveryOnOpen() {
    val sealer = KeystoreSealer(keys)
    val plain = "value".encodeToByteArray()
    keys.failure = java.security.InvalidKeyException("lost", KeyPermanentlyInvalidatedException())
    val sealed = sealer.seal(plain)
    assertEquals(1, keys.created)
    assertFailsWith<UnusableSecrets> { sealer.open(sealed) }
    keys.failure = null
    assertTrue(plain.contentEquals(sealer.open(sealed)))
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
