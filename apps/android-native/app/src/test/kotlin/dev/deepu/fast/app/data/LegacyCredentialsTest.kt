package dev.deepu.fast.app.data

import dev.deepu.fast.core.EnvironmentId
import dev.deepu.fast.core.auth.Credential
import dev.deepu.fast.core.auth.TokenBinding
import dev.deepu.fast.core.net.WireJson
import java.io.File
import java.io.IOException
import kotlin.io.path.createTempDirectory
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.builtins.ListSerializer

class LegacyCredentialsTest {
  private val dir = createTempDirectory("legacy").toFile()
  private val file = File(dir, "credentials.bin")
  private val sealer = ScriptedSealer()
  private val now = 1_000L

  private fun legacy() = LegacyCredentials(file, sealer) { now }

  private fun stored(vararg credentials: Credential) {
    file.writeBytes(sealer.seal(WireJson.encodeToString(ListSerializer(Credential.serializer()), credentials.toList()).encodeToByteArray()))
  }

  @AfterTest
  fun cleanUp() {
    dir.deleteRecursively()
  }

  @Test
  fun aBearerCredentialForTheSameHostReadsAcrossOriginSpellings() = runTest {
    val desk = credential("desk", "http://Desk.local:80/")
    stored(desk)

    assertEquals(desk, legacy().read(EnvironmentId("desk"), "http://desk.local"))
  }

  @Test
  fun aCredentialThatDoesNotMatchItsRegistrationIsNotOffered() = runTest {
    stored(
      credential("moved", "http://old.local"),
      credential("expired", "http://expired.local", expiresAt = now),
      credential("dpop", "http://dpop.local", binding = TokenBinding.Dpop("key")),
    )
    val legacy = legacy()

    assertNull(legacy.read(EnvironmentId("moved"), "http://new.local"))
    assertNull(legacy.read(EnvironmentId("expired"), "http://expired.local"))
    assertNull(legacy.read(EnvironmentId("dpop"), "http://dpop.local"))
    assertNull(legacy.read(EnvironmentId("absent"), "http://absent.local"))
  }

  @Test
  fun anUnusableFileReadsAsEmptyAndIsNeverDeleted() = runTest {
    stored(credential("desk", "http://desk.local"))
    val bytes = file.readBytes()
    sealer.failNextOpen = UnusableSecrets(IllegalStateException("bad tag"))

    assertNull(legacy().read(EnvironmentId("desk"), "http://desk.local"))

    assertContentEquals(bytes, file.readBytes())
    assertFalse(sealer.keyDiscarded)
  }

  @Test
  fun undecodableOpenedBytesAreKept() = runTest {
    file.writeBytes(sealer.seal("not credentials".encodeToByteArray()))
    val bytes = file.readBytes()

    assertNull(legacy().read(EnvironmentId("desk"), "http://desk.local"))

    assertContentEquals(bytes, file.readBytes())
    assertFalse(sealer.keyDiscarded)
  }

  @Test
  fun aTransientFailureThrowsAndTheNextReadSucceeds() = runTest {
    val desk = credential("desk", "http://desk.local")
    stored(desk)
    val legacy = legacy()
    sealer.failNextOpen = IOException("keystore busy")

    assertFailsWith<IOException> { legacy.read(EnvironmentId("desk"), "http://desk.local") }

    assertEquals(desk, legacy.read(EnvironmentId("desk"), "http://desk.local"))
  }

  @Test
  fun discardRemovesTheFileAndTheKey() = runTest {
    stored(credential("desk", "http://desk.local"))
    val legacy = legacy()

    legacy.discard()

    assertFalse(file.exists())
    assertTrue(sealer.keyDiscarded)
    assertNull(legacy.read(EnvironmentId("desk"), "http://desk.local"))
  }

  private fun credential(id: String, origin: String, expiresAt: Long = Long.MAX_VALUE, binding: TokenBinding = TokenBinding.Bearer) =
    Credential(EnvironmentId(id), origin, "token-$id", binding, emptyList(), expiresAt)
}
