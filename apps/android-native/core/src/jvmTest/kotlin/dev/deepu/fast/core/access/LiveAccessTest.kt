package dev.deepu.fast.core.access

import dev.deepu.fast.core.EnvironmentId
import dev.deepu.fast.core.auth.Origin
import dev.deepu.fast.core.auth.SealedProofKeys
import dev.deepu.fast.core.auth.unpadded
import dev.deepu.fast.core.cloud.*
import dev.deepu.fast.core.net.HttpRequest
import dev.deepu.fast.core.net.HttpResponse
import dev.deepu.fast.core.persist.CredentialRef
import dev.deepu.fast.core.persist.MemoryVault
import kotlinx.coroutines.test.runTest
import kotlin.test.*

class LiveAccessTest {
  @Test fun onlyTheDiscoveredAccountAndOriginalLinkCanBeRemoved() = runTest {
    val vault = MemoryVault()
    vault.write(CredentialRef("connect.clerk"), "stored")
    val keys = SealedProofKeys(vault)
    val route = ConnectRoute(EnvironmentId("desk"), Origin("https", "desk.test", null), Provenance.ManagedTunnel,
      Membership("owner", 1735689600000))
    val link = assertNotNull(route.registration({ http, version ->
      CloudAccountEngine(http, vault, keys, { 1800000000000 }, { "nonce" }, version)
    }) { true })
    val claims = """{"iss":"$CLERK_ORIGIN","sub":"owner","aud":"t3-code-relay","exp":1893456000}"""
    val jwt = "header.${unpadded.encode(claims.encodeToByteArray())}.sig"
    var user = "other"
    var linkedAt = "2025-01-02T00:00:00.000Z"
    val deletes = mutableListOf<HttpRequest>()
    val http = CloudHttp { request ->
      val body = when {
        request.url.startsWith("$CLERK_ORIGIN/v1/client?") ->
          """{"response":{"sessions":[{"id":"s","status":"active","user":{"id":"$user"}}]}}"""
        request.url.contains("/tokens/") -> """{"response":{"jwt":"$jwt"}}"""
        request.url == "$RELAY_ORIGIN/v1/environments" ->
          """{"environments":[{"environmentId":"desk","label":"Desk","linkedAt":"$linkedAt","endpoint":{"providerKind":"t3_relay","httpBaseUrl":"https://desk.test","wsBaseUrl":"wss://desk.test/ws"}}]}"""
        request.method == "DELETE" -> {
          deletes += request
          """{"ok":true}"""
        }
        else -> error("Unexpected request")
      }
      CloudResponse(HttpResponse(200, body))
    }
    assertFails { link.deregister(http, "test") }
    user = "owner"
    assertFalse(link.deregister(http, "test"))
    assertTrue(deletes.isEmpty())
    linkedAt = "2025-01-01T00:00:00.000Z"
    assertTrue(link.deregister(http, "test"))
    assertEquals("$RELAY_ORIGIN/v1/client/environment-links/desk?linkedAt=2025-01-01T00%3A00%3A00.000Z", deletes.single().url)
    assertEquals(listOf("Authorization" to "Bearer $jwt"), deletes.single().headers)
  }
}
