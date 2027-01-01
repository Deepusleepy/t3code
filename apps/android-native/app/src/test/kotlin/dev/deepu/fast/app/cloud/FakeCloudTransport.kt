package dev.deepu.fast.app.cloud

import android.os.Looper
import dev.deepu.fast.core.cloud.CLERK_ORIGIN
import dev.deepu.fast.core.cloud.CloudHttp
import dev.deepu.fast.core.cloud.CloudResponse
import dev.deepu.fast.core.net.HttpRequest
import dev.deepu.fast.core.net.HttpResponse
import java.time.Instant
import java.util.Base64
import java.util.concurrent.CopyOnWriteArrayList

private const val user = """{"id":"user","primary_email_address_id":"e","email_addresses":[{"id":"e","email_address":"alex@example.org"}]}"""
private const val session = """{"id":"client","sessions":[{"id":"sid","status":"active","user":$user}]}"""
private const val complete = """{"response":{"status":"complete","created_session_id":"sid"},"client":$session}"""
private const val email = """{"strategy":"email_code","email_address_id":"e"}"""
private const val second = """{"response":{"id":"attempt","status":"needs_second_factor","supported_second_factors":[{"strategy":"totp"},{"strategy":"backup_code"}]}}"""
private const val token = """{"access_token":"relay","token_type":"DPoP","issued_token_type":"urn:ietf:params:oauth:token-type:access_token","expires_in":1800,"scope":"environment:status environment:connect"}"""
private const val endpoint = """{"httpBaseUrl":"https://host.example/","wsBaseUrl":"wss://host.example/ws","providerKind":"cloudflare_tunnel"}"""
private const val date = "2025-01-01T00:00:00Z"
private const val record = """{"environmentId":"desk","label":"Desktop","linkedAt":"$date","endpoint":$endpoint}"""
private const val manual = """{"environmentId":"publish","label":"Publisher","linkedAt":"$date","endpoint":{"providerKind":"manual","httpBaseUrl":"https://publish.example","wsBaseUrl":"wss://publish.example"}}"""
private const val access = """{"access_token":"access","token_type":"DPoP","expires_in":3600,"scope":"chat:read"}"""
internal const val fingerprint = "n4bQgYhMfWWaL-qgxVrQFaO_TxsrC4Is0V1sFbDwCgg"

internal class FakeCloudTransport : CloudHttp {
  val calls = CopyOnWriteArrayList<HttpRequest>()
  var restored = false
  var password = false
  var pending = false
  var revoked = false
  var online = true
  var hostRequest = false
  var approved = false
  var discoveryFails = false
  var restoreFails = false
  var intercept: suspend (String) -> CloudResponse? = { null }
  var now = System.currentTimeMillis()
  private val expires get() = Instant.ofEpochMilli(now + 300_000).toString()

  private fun request(status: String) =
    """{"requestId":"hr_aaaaaaaaaaaaaaaa","environmentId":"linux","status":"$status","environmentPublicKey":"dGVzdA==","hostKeyThumbprint":"$fingerprint","reported":{"hostName":"Linux"},"expiresAt":"$expires"}"""

  private fun ok(body: String, auth: String? = null) = CloudResponse(HttpResponse(200, body), auth)
  fun twoComputers() = ok("""{"environments":[$record,${record.replace("desk", "away")}]}""")
  private fun fail(status: Int, code: String) = CloudResponse(HttpResponse(status, """{"code":"$code"}"""))

  override suspend fun execute(request: HttpRequest): CloudResponse {
    check(Looper.myLooper() != Looper.getMainLooper())
    calls.add(request)
    val url = request.url.substringBefore('?')
    intercept(url)?.let { return it }
    val factors = if (password) """{"strategy":"password"},$email""" else email
    val challenge = """{"response":{"id":"attempt","status":"needs_first_factor","supported_first_factors":[$factors]}}"""
    return when {
      url.endsWith("/client") -> when {
        restoreFails -> fail(503, "unavailable")
        restored -> ok("""{"response":$session}""")
        else -> ok("""{"response":{"id":"client","sessions":[]}}""", "native")
      }
      url.endsWith("/sign_ins") || url.endsWith("/prepare_first_factor") -> ok(challenge)
      url.endsWith("/attempt_first_factor") -> when (request.body) {
        "strategy=password&password=pass" -> ok(second)
        "strategy=email_code&code=001234" -> ok(complete)
        else -> fail(422, "form_code_incorrect")
      }
      url.endsWith("/attempt_second_factor") -> when (request.body) {
        "strategy=totp&code=987654", "strategy=backup_code&code=abc-123" -> ok(complete)
        else -> fail(422, "form_code_incorrect")
      }
      url.endsWith("/tokens/t3-relay") -> {
        val claims = """{"iss":"$CLERK_ORIGIN","sub":"user","exp":${now / 1000 + 3600},"aud":"t3-code-relay"}"""
        val payload = Base64.getUrlEncoder().withoutPadding().encodeToString(claims.toByteArray())
        ok("""{"object":"token","jwt":"h.$payload.s"}""")
      }
      url.endsWith("/environments") -> if (discoveryFails) fail(503, "unavailable")
        else ok("""{"environments":[$record,$record,$manual]}""")
      url.endsWith("/host-requests") -> ok("""{"requests":[${if (hostRequest) request("pending") else if (approved) request("approved") else ""}]}""")
      url.endsWith("/approve") || url.endsWith("/reject") -> {
        hostRequest = false
        approved = url.endsWith("/approve")
        ok(request(if (url.endsWith("/approve")) "approved" else "rejected"))
      }
      url.endsWith("/dpop-token") -> ok(token)
      url.endsWith("/desk/status") -> ok("""{"environmentId":"desk","endpoint":$endpoint,"status":"${if (online) "online" else "offline"}","checkedAt":"$date"}""")
      url.endsWith("/desk/connect") -> if (revoked) fail(403, "auth_invalid")
        else ok("""{"environmentId":"desk","credential":"grant","endpoint":$endpoint,"expiresAt":"$expires"}""")
      url.endsWith("/.well-known/t3/environment") -> ok("""{"environmentId":"desk","label":"Desktop","orchestrationProtocolVersion":2}""")
      url.endsWith("/oauth/token") -> if (pending) fail(403, "connect_approval_pending") else ok(access)
      url.endsWith("/remove") -> ok("{}")
      else -> error("Unexpected endpoint")
    }
  }
}
