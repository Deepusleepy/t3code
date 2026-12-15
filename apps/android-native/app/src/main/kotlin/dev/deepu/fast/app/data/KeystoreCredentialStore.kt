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

fun KeystoreCredentialStore(file: File): SealedCredentialStore =
  SealedCredentialStore(file, KeystoreSealer) { unusable ->
    Log.w("KeystoreCredentialStore", "Saved credentials can't be opened; discarding them so hosts can be paired again", unusable)
  }

private object KeystoreSealer : CredentialSealer {
  private const val KEYSTORE = "AndroidKeyStore"
  private const val ALIAS = "fast.credentials"
  private const val TRANSFORMATION = "AES/GCM/NoPadding"
  private const val IV_BYTES = 12
  private const val TAG_BITS = 128

  override fun seal(plain: ByteArray): ByteArray {
    val cipher = Cipher.getInstance(TRANSFORMATION)
    cipher.init(Cipher.ENCRYPT_MODE, key())
    return cipher.iv + cipher.doFinal(plain)
  }

  override fun open(sealed: ByteArray): ByteArray {
    if (sealed.size <= IV_BYTES) throw UnusableCredentials(IllegalStateException("Sealed credentials are truncated"))
    return try {
      val cipher = Cipher.getInstance(TRANSFORMATION)
      cipher.init(Cipher.DECRYPT_MODE, key(), GCMParameterSpec(TAG_BITS, sealed, 0, IV_BYTES))
      cipher.doFinal(sealed, IV_BYTES, sealed.size - IV_BYTES)
    } catch (tampered: BadPaddingException) {
      throw UnusableCredentials(tampered)
    } catch (truncated: IllegalBlockSizeException) {
      throw UnusableCredentials(truncated)
    } catch (invalidated: KeyPermanentlyInvalidatedException) {
      throw UnusableCredentials(invalidated)
    } catch (unrecoverable: UnrecoverableKeyException) {
      throw UnusableCredentials(unrecoverable)
    }
  }

  override fun discardKey() {
    KeyStore.getInstance(KEYSTORE).apply { load(null) }.deleteEntry(ALIAS)
  }

  private fun key(): SecretKey {
    val store = KeyStore.getInstance(KEYSTORE).apply { load(null) }
    (store.getEntry(ALIAS, null) as? KeyStore.SecretKeyEntry)?.let { return it.secretKey }
    val generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, KEYSTORE)
    generator.init(
      KeyGenParameterSpec.Builder(ALIAS, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
        .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
        .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
        .setKeySize(256)
        .build(),
    )
    return generator.generateKey()
  }
}
