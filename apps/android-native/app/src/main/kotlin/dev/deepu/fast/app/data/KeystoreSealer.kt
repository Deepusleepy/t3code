package dev.deepu.fast.app.data

import android.os.Build
import android.security.KeyStoreException
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyPermanentlyInvalidatedException
import android.security.keystore.KeyProperties
import android.util.Log
import java.io.File
import java.security.KeyStore
import java.security.UnrecoverableKeyException
import javax.crypto.AEADBadTagException
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

class UnusableSecrets(cause: Throwable) : Exception(cause)

interface SecretSealer {
  fun seal(plain: ByteArray): ByteArray

  /** Throws [UnusableSecrets] only when the sealed bytes can never be opened again. Any other failure is transient. */
  fun open(sealed: ByteArray): ByteArray

  fun discardKey()
}

fun KeystoreSecretVault(noBackupDir: File): SealedSecretVault = KeystoreSecretVault { noBackupDir }

fun KeystoreSecretVault(noBackupDir: () -> File): SealedSecretVault =
  SealedSecretVault({ File(noBackupDir(), "vault.bin") }, KeystoreSealer(AndroidKeystoreKeys("fast.vault"))) { unusable ->
    Log.w("SealedSecretVault", "The vault can't be opened; discarding it so hosts can be paired again", unusable)
  }

/** Its `getEntry` and `containsAlias` say that a key is not there when the key store could not answer. Only `getKey` tells the two apart. */
internal object AndroidKeyStore {
  val instance: KeyStore by lazy { KeyStore.getInstance("AndroidKeyStore").apply { load(null) } }
}

/** Whether a key that failed is lost for good. Any other failure may pass. Android drops the cause when it reports a key as invalidated. */
internal fun Exception.meansKeyLost(androidLookup: Boolean = false): Boolean {
  for (cause in generateSequence<Throwable>(this) { it.cause }) {
    if (cause is KeyPermanentlyInvalidatedException) return true
    if (Build.VERSION.SDK_INT >= 33 && cause is KeyStoreException) {
      return cause.numericErrorCode == KeyStoreException.ERROR_KEY_CORRUPTED || cause.numericErrorCode == KeyStoreException.ERROR_KEY_DOES_NOT_EXIST
    }
  }
  return androidLookup && this is UnrecoverableKeyException && cause == null
}

/** The key that seals one file. [existing] is null only when the key is gone; any failure to reach it throws. */
interface SealingKeys {
  fun existing(): SecretKey?

  fun create(): SecretKey

  fun discard()
}

class AndroidKeystoreKeys(private val alias: String) : SealingKeys {
  override fun existing(): SecretKey? =
    try {
      store().getKey(alias, null) as? SecretKey
    } catch (failure: Exception) {
      if (failure.meansKeyLost(androidLookup = true)) null else throw failure
    }

  override fun create(): SecretKey {
    val generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, KEYSTORE)
    generator.init(
      KeyGenParameterSpec.Builder(alias, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
        .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
        .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
        .setKeySize(256)
        .build(),
    )
    return generator.generateKey()
  }

  override fun discard() {
    store().deleteEntry(alias)
  }

  private fun store(): KeyStore = AndroidKeyStore.instance

  private companion object {
    const val KEYSTORE = "AndroidKeyStore"
  }
}

/**
 * Seals with AES-GCM under [keys]. Sealed bytes count as never openable again only when they are
 * too short to hold a seal, their key was permanently invalidated or is gone, or the key rejects
 * their tag. Every other failure of the key provider is transient and is thrown as it came.
 */
class KeystoreSealer(private val keys: SealingKeys) : SecretSealer {
  override fun seal(plain: ByteArray): ByteArray = try {
    seal(plain, keys.existing() ?: keys.create())
  } catch (failure: Exception) {
    if (!failure.meansKeyLost()) throw failure
    keys.discard()
    seal(plain, keys.create())
  }

  private fun seal(plain: ByteArray, key: SecretKey): ByteArray {
    val cipher = Cipher.getInstance(TRANSFORMATION)
    cipher.init(Cipher.ENCRYPT_MODE, key)
    return cipher.iv + cipher.doFinal(plain)
  }

  override fun open(sealed: ByteArray): ByteArray {
    if (sealed.size < IV_BYTES + TAG_BITS / 8) throw UnusableSecrets(IllegalStateException("Sealed secrets are truncated"))
    return try {
      val key = keys.existing() ?: throw UnusableSecrets(IllegalStateException("The key that sealed these secrets is gone"))
      val cipher = Cipher.getInstance(TRANSFORMATION)
      cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(TAG_BITS, sealed, 0, IV_BYTES))
      cipher.doFinal(sealed, IV_BYTES, sealed.size - IV_BYTES)
    } catch (failure: Exception) {
      if (failure is AEADBadTagException || failure.meansKeyLost()) throw UnusableSecrets(failure)
      throw failure
    }
  }

  override fun discardKey() = keys.discard()

  private companion object {
    const val TRANSFORMATION = "AES/GCM/NoPadding"
    const val IV_BYTES = 12
    const val TAG_BITS = 128
  }
}
