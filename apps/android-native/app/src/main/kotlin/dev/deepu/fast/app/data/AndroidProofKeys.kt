package dev.deepu.fast.app.data

import android.os.Build
import android.security.KeyStoreException
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyPermanentlyInvalidatedException
import android.security.keystore.KeyProperties
import android.util.Log
import dev.deepu.fast.app.BuildConfig
import dev.deepu.fast.core.auth.JcaProofKey
import dev.deepu.fast.core.auth.JcaProofKeys
import dev.deepu.fast.core.auth.ProofKey
import dev.deepu.fast.core.auth.ProofKeyLost
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.KeyStore
import java.security.UnrecoverableKeyException
import java.security.spec.ECGenParameterSpec
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

internal class AndroidProofKeys : JcaProofKeys() {
  private val store by lazy { KeyStore.getInstance("AndroidKeyStore").apply { load(null) } }

  override suspend fun warm() {
    withContext(Dispatchers.IO) { store }
  }

  override suspend fun create(alias: String) = withContext(Dispatchers.IO) {
    val generator = KeyPairGenerator.getInstance(KeyProperties.KEY_ALGORITHM_EC, "AndroidKeyStore")
    generator.initialize(
      KeyGenParameterSpec.Builder(PREFIX + alias, KeyProperties.PURPOSE_SIGN)
        .setAlgorithmParameterSpec(ECGenParameterSpec("secp256r1"))
        .setDigests(KeyProperties.DIGEST_SHA256)
        .build()
    )
    signingKey(generator.generateKeyPair())
  }

  override suspend fun load(alias: String): ProofKey? = withContext(Dispatchers.IO) {
    val entry = withProofKey { store.getEntry(PREFIX + alias, null) } as? KeyStore.PrivateKeyEntry ?: return@withContext null
    signingKey(KeyPair(entry.certificate.publicKey, entry.privateKey))
  }

  override suspend fun delete(alias: String) = withContext(Dispatchers.IO) { store.deleteEntry(PREFIX + alias) }

  override suspend fun clear() = withContext(Dispatchers.IO) {
    store.aliases().toList().filter { it.startsWith(PREFIX) }.forEach(store::deleteEntry)
  }

  private fun signingKey(pair: KeyPair): ProofKey {
    val key = JcaProofKey(pair)
    return object : ProofKey by key {
      override suspend fun sign(input: ByteArray): ByteArray = withContext(Dispatchers.IO) {
        val start = if (BuildConfig.BENCH_BUILD) System.nanoTime() else 0L
        val raw = withProofKey { key.sign(input) }
        if (BuildConfig.BENCH_BUILD) Log.i("T3Perf", "dpop_sign_us=${(System.nanoTime() - start) / 1000}")
        raw
      }
    }
  }

  private inline fun <T> withProofKey(block: () -> T): T = try {
    block()
  } catch (failure: Exception) {
    for (cause in generateSequence<Throwable>(failure) { it.cause }) {
      if (cause is KeyPermanentlyInvalidatedException) throw ProofKeyLost()
      if (Build.VERSION.SDK_INT >= 33 && cause is KeyStoreException) {
        when (cause.numericErrorCode) {
          KeyStoreException.ERROR_KEY_CORRUPTED, KeyStoreException.ERROR_KEY_DOES_NOT_EXIST -> throw ProofKeyLost()
          else -> throw failure
        }
      }
    }
    if (failure is UnrecoverableKeyException && failure.cause == null) throw ProofKeyLost()
    throw failure
  }

  private companion object {
    const val PREFIX = "fast.dpop."
  }
}
