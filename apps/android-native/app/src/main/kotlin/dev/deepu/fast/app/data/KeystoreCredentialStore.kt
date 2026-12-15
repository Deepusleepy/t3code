package dev.deepu.fast.app.data

import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import dev.deepu.fast.core.EnvironmentId
import dev.deepu.fast.core.auth.Credential
import dev.deepu.fast.core.auth.CredentialStore
import android.util.Log
import java.io.File
import java.io.IOException
import java.security.GeneralSecurityException
import java.security.ProviderException
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json

class KeystoreCredentialStore(private val file: File) : CredentialStore {
  private val lock = Mutex()
  private var cache: MutableMap<EnvironmentId, Credential>? = null

  override suspend fun load(environmentId: EnvironmentId): Credential? = lock.withLock { all()[environmentId] }

  override suspend fun save(credential: Credential) = lock.withLock {
    all()[credential.environmentId] = credential
    persist()
  }

  override suspend fun remove(environmentId: EnvironmentId) = lock.withLock {
    if (all().remove(environmentId) != null) persist()
  }

  private suspend fun all(): MutableMap<EnvironmentId, Credential> =
    cache ?: withContext(Dispatchers.IO) { readFile() }.associateBy { it.environmentId }.toMutableMap().also { cache = it }

  private fun readFile(): List<Credential> =
    try {
      decryptFile()
    } catch (unreadable: GeneralSecurityException) {
      discardUnreadable(unreadable)
    } catch (unreadable: ProviderException) {
      discardUnreadable(unreadable)
    } catch (unreadable: IOException) {
      discardUnreadable(unreadable)
    } catch (unreadable: IllegalArgumentException) {
      discardUnreadable(unreadable)
    }

  private fun decryptFile(): List<Credential> {
    if (!file.exists()) return emptyList()
    val bytes = file.readBytes()
    if (bytes.size <= IV_BYTES) return emptyList()
    val cipher = Cipher.getInstance(TRANSFORMATION)
    cipher.init(Cipher.DECRYPT_MODE, key(), GCMParameterSpec(TAG_BITS, bytes, 0, IV_BYTES))
    val plain = cipher.doFinal(bytes, IV_BYTES, bytes.size - IV_BYTES)
    return Json.decodeFromString(serializer, plain.decodeToString())
  }

  private fun discardUnreadable(failure: Exception): List<Credential> {
    Log.w(TAG, "Saved credentials are unreadable; discarding them so hosts can be paired again", failure)
    file.delete()
    KeyStore.getInstance(KEYSTORE).apply { load(null) }.deleteEntry(ALIAS)
    return emptyList()
  }

  private suspend fun persist() = withContext(Dispatchers.IO) {
    val cipher = Cipher.getInstance(TRANSFORMATION)
    cipher.init(Cipher.ENCRYPT_MODE, key())
    val sealed = cipher.iv + cipher.doFinal(Json.encodeToString(serializer, all().values.toList()).encodeToByteArray())
    val temp = File(file.parentFile, file.name + ".tmp")
    temp.writeBytes(sealed)
    check(temp.renameTo(file)) { "Could not replace ${file.name}" }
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

  private companion object {
    const val TAG = "KeystoreCredentialStore"
    const val KEYSTORE = "AndroidKeyStore"
    const val ALIAS = "fast.credentials"
    const val TRANSFORMATION = "AES/GCM/NoPadding"
    const val IV_BYTES = 12
    const val TAG_BITS = 128
    val serializer = ListSerializer(Credential.serializer())
  }
}
