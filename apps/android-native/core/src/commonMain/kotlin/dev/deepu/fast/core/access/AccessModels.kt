package dev.deepu.fast.core.access

import dev.deepu.fast.core.EnvironmentId
import dev.deepu.fast.core.ThreadId
import dev.deepu.fast.core.auth.Origin
import dev.deepu.fast.core.auth.PairingLinks
import dev.deepu.fast.core.cloud.CloudHttp
import dev.deepu.fast.core.cloud.RELAY_ORIGIN
import dev.deepu.fast.core.cloud.segment
import dev.deepu.fast.core.net.HttpRequest
import dev.deepu.fast.core.net.HttpTransport

enum class Permission(val wire: String, val title: String) {
  Read("orchestration:read", "Read conversations"),
  Operate("orchestration:operate", "Run agents and manage threads"),
  Settings("settings:write", "Change settings"),
  Providers("providers:manage", "Manage providers"),
  Maintain("environment:maintain", "Maintain the server"),
  Preview("preview:operate", "Control previews"),
  Diagnostics("diagnostics:read", "Read diagnostics"),
  TerminalRead("terminal:read", "Read terminals"),
  TerminalOperate("terminal:operate", "Run terminal commands"),
  SourceControl("source-control:write", "Change source control"),
  FilesRead("filesystem:read", "Read files"),
  FilesWrite("filesystem:write", "Write files"),
  RelayRead("relay:read", "View relay status"),
  AccessRead("access:read", "View access"),
  AccessWrite("access:write", "Manage access"),
  RelayWrite("relay:write", "Control relay"),
  RelayConfigure("relay:configure", "Configure relay"),
}

data class AccessGrant(
  val effective: Set<Permission>,
  val delegatable: Set<Permission>,
  val sessionId: String?,
) {
  val canManage get() = Permission.AccessWrite in effective
  val canInspect get() = Permission.AccessRead in effective
  val canShare get() = canManage && Permission.Read in effective
  val canStop get() = canShare && Permission.Operate in effective
  val full get() = delegatable - Permission.RelayConfigure
  val readOnly get() = delegatable.intersect(setOf(Permission.Read, Permission.FilesRead, Permission.Diagnostics, Permission.TerminalRead))

  fun allows(selected: Set<Permission>) = canManage && selected.isNotEmpty() && delegatable.containsAll(selected) &&
    (Permission.TerminalOperate !in selected || Permission.TerminalRead in selected || Permission.TerminalRead !in delegatable)
}

fun Set<Permission>.toggle(scope: Permission): Set<Permission> = when {
  scope == Permission.TerminalRead && scope in this -> this - scope - Permission.TerminalOperate
  scope in this -> this - scope
  scope == Permission.TerminalOperate -> this + scope + Permission.TerminalRead
  else -> this + scope
}

data class ClientSession(
  val id: String,
  val subject: String,
  val permissions: Set<Permission>,
  val method: String,
  val label: String?,
  val deviceType: String,
  val os: String?,
  val browser: String?,
  val ipAddress: String?,
  val userAgent: String?,
  val issuedAt: Long,
  val expiresAt: Long,
  val lastConnectedAt: Long?,
  val connected: Boolean,
  val current: Boolean,
  val proofKeyThumbprint: String?,
) {
  val name get() = label ?: listOfNotNull(os, browser).joinToString(" · ").ifBlank { subject }
}

data class PendingLink(
  val id: String,
  val subject: String,
  val label: String?,
  val permissions: Set<Permission>,
  val createdAt: Long,
  val expiresAt: Long,
)

data class SharedConversation(
  val threadId: ThreadId,
  val shareId: String,
  val title: String,
  val guestName: String?,
  val expiresAt: Long?,
)

class PairingEndpoint private constructor(val origin: Origin, val hosted: Boolean) {
  companion object {
    fun direct(origin: Origin) = PairingEndpoint(origin, false)

    fun advertised(raw: String): PairingEndpoint? {
      val (url, hosted) = AccessWire.endpoint(raw) ?: return null
      val target = PairingLinks.parseUrl(url) ?: return null
      if (!target.isWeb || !url.startsWith("${target.scheme}://") || target.origin.host == "app.t3.codes") return null
      return PairingEndpoint(target.origin, hosted && target.scheme == "https")
    }
  }

  internal fun url(code: String): String {
    val base = if (hosted) "https://app.t3.codes/pair?host=${PairingLinks.formEncode(origin.value)}" else "${origin.value}/pair"
    return "$base#token=${PairingLinks.formEncode(code).replace("+", "%20")}"
  }
}

class PairingSecret(val id: String, val code: String, val expiresAt: Long, endpoint: PairingEndpoint) {
  val url = endpoint.url(code)
}

class GuestSecret(val share: SharedConversation, val url: String)

class AccessHost(
  val id: EnvironmentId,
  val name: String,
  val origin: Origin,
  val authenticatedHttp: HttpTransport,
  val rpc: AccessRpc,
  val registration: ServerRegistration? = null,
  val pairingEndpoint: PairingEndpoint = PairingEndpoint.direct(origin),
)

class ServerRegistration(
  val accountId: String,
  val environmentId: EnvironmentId,
  val linkedAt: String,
  private val http: CloudHttp,
  private val accountToken: suspend (String) -> String?,
) {
  suspend fun deregister(): Boolean {
    require(accountId.isNotBlank() && linkedAt.isNotBlank())
    val url = "$RELAY_ORIGIN/v1/client/environment-links/${segment(environmentId.value)}?linkedAt=${segment(linkedAt)}"
    val token = requireNotNull(accountToken(accountId)).also { require(it.isNotBlank()) }
    val request = HttpRequest("DELETE", url, listOf("Authorization" to "Bearer $token"))
    return AccessWire.ok(http.execute(request).checked().body)
  }
}
