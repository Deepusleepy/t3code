package dev.deepu.fast.app.data

import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyPermanentlyInvalidatedException
import android.security.keystore.KeyProperties
import android.util.Log
import java.io.File
import java.security.KeyStore
import java.security.UnrecoverableKeyException
import javax.crypto.BadPaddingException
import javax.crypto.Cipher
import javax.crypto.IllegalBlockSizeException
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

fun KeystoreSecretVault(noBackupDir: File): SealedSecretVault =
  SealedSecretVault(File(noBackupDir, "vault.bin"), AndroidKeystoreSealer("fast.vault")) { unusable ->
    Log.w("SealedSecretVault", "The vault can't be opened; discarding it so hosts can be paired again", unusable)
  }

fun KeystoreLegacyCredentials(noBackupDir: File): LegacyCredentials =
  LegacyCredentials(File(noBackupDir, "credentials.bin"), AndroidKeystoreSealer("fast.credentials"))

class AndroidKeystoreSealer(private val alias: String) : SecretSealer {
  override fun seal(plain: ByteArray): ByteArray {
    val cipher = Cipher.getInstance(TRANSFORMATION)
    cipher.init(Cipher.ENCRYPT_MODE, key())
    return cipher.iv + cipher.doFinal(plain)
  }

  override fun open(sealed: ByteArray): ByteArray {
    if (sealed.size <= IV_BYTES) throw UnusableSecrets(IllegalStateException("Sealed secrets are truncated"))
    return try {
      val cipher = Cipher.getInstance(TRANSFORMATION)
      cipher.init(Cipher.DECRYPT_MODE, key(), GCMParameterSpec(TAG_BITS, sealed, 0, IV_BYTES))
      cipher.doFinal(sealed, IV_BYTES, sealed.size - IV_BYTES)
    } catch (tampered: BadPaddingException) {
      throw UnusableSecrets(tampered)
    } catch (truncated: IllegalBlockSizeException) {
      throw UnusableSecrets(truncated)
    } catch (invalidated: KeyPermanentlyInvalidatedException) {
      throw UnusableSecrets(invalidated)
    } catch (unrecoverable: UnrecoverableKeyException) {
      throw UnusableSecrets(unrecoverable)
    }
  }

  override fun discardKey() {
    KeyStore.getInstance(KEYSTORE).apply { load(null) }.deleteEntry(alias)
  }

  private fun key(): SecretKey {
    val store = KeyStore.getInstance(KEYSTORE).apply { load(null) }
    (store.getEntry(alias, null) as? KeyStore.SecretKeyEntry)?.let { return it.secretKey }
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

  private companion object {
    const val KEYSTORE = "AndroidKeyStore"
    const val TRANSFORMATION = "AES/GCM/NoPadding"
    const val IV_BYTES = 12
    const val TAG_BITS = 128
  }
}
