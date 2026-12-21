package dev.deepu.fast.core.auth

import dev.deepu.fast.core.persist.CredentialRef
import dev.deepu.fast.core.persist.SecretVault
import java.math.BigInteger
import java.security.KeyFactory
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.MessageDigest
import java.security.Signature
import java.security.interfaces.ECPublicKey
import java.security.spec.ECGenParameterSpec
import java.security.spec.PKCS8EncodedKeySpec
import java.security.spec.X509EncodedKeySpec

abstract class JcaProofKeys : ProofKeys {
  override fun sha256(bytes: ByteArray): ByteArray = SHA256.get().digest(bytes)

  private companion object {
    val SHA256: ThreadLocal<MessageDigest> = ThreadLocal.withInitial { MessageDigest.getInstance("SHA-256") }
  }
}

class JcaProofKey(private val pair: KeyPair) : ProofKey {
  private val point = (pair.public as ECPublicKey).w
  override val x = coordinate(point.affineX)
  override val y = coordinate(point.affineY)

  private fun coordinate(value: BigInteger): String {
    val bytes = value.toByteArray()
    val length = minOf(bytes.size, 32)
    return unpadded.encode(bytes.copyInto(ByteArray(32), 32 - length, bytes.size - length))
  }

  override suspend fun sign(input: ByteArray): ByteArray {
    val signer = SIGNER.get()
    signer.initSign(pair.private)
    signer.update(input)
    return rawSignature(signer.sign())
  }

  private fun rawSignature(der: ByteArray): ByteArray {
    require(der[0].toInt() == 0x30 && der[1].toInt() == der.size - 2)
    val raw = ByteArray(64)
    var offset = 2
    repeat(2) { index ->
      require(der[offset++].toInt() == 2)
      val size = der[offset++].toInt()
      require(size in 1..32 || size == 33 && der[offset].toInt() == 0)
      val length = minOf(size, 32)
      offset += size
      der.copyInto(raw, (index + 1) * 32 - length, offset - length, offset)
    }
    require(offset == der.size)
    return raw
  }

  private companion object {
    val SIGNER: ThreadLocal<Signature> = ThreadLocal.withInitial { Signature.getInstance("SHA256withECDSA") }
  }
}

class SealedProofKeys(private val vault: SecretVault) : JcaProofKeys() {
  private fun ref(alias: String) = CredentialRef("dpop.$alias")

  override suspend fun create(alias: String): ProofKey {
    val generator = KeyPairGenerator.getInstance("EC")
    generator.initialize(ECGenParameterSpec("secp256r1"))
    val pair = generator.generateKeyPair()
    vault.write(ref(alias), unpadded.encode(pair.public.encoded) + "." + unpadded.encode(pair.private.encoded))
    return JcaProofKey(pair)
  }

  override suspend fun load(alias: String): ProofKey? {
    val encoded = vault.read(ref(alias)) ?: return null
    val factory = EC_KEY_FACTORY.get()
    return try {
      val public = factory.generatePublic(X509EncodedKeySpec(unpadded.decode(encoded.substringBefore('.'))))
      val private = factory.generatePrivate(PKCS8EncodedKeySpec(unpadded.decode(encoded.substringAfter('.'))))
      JcaProofKey(KeyPair(public, private))
    } catch (_: java.security.spec.InvalidKeySpecException) {
      null
    } catch (_: IllegalArgumentException) {
      null
    }
  }

  override suspend fun delete(alias: String) = vault.delete(ref(alias))

  override suspend fun clear() = Unit

  private companion object {
    val EC_KEY_FACTORY: ThreadLocal<KeyFactory> = ThreadLocal.withInitial { KeyFactory.getInstance("EC") }
  }
}
