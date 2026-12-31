package dev.deepu.fast.core.access

import dev.deepu.fast.core.EnvironmentId
import dev.deepu.fast.core.ThreadId
import dev.deepu.fast.core.auth.PairingLinks
import dev.deepu.fast.core.domain.Timestamp
import dev.deepu.fast.core.evidence.JsonTree
import dev.deepu.fast.core.evidence.JsonTree.Obj
import dev.deepu.fast.core.wire.IsoTime
import dev.deepu.fast.core.wire.JsonWriter

internal data class AccessSnapshot(
  val revision: Long,
  val clients: List<ClientSession>,
  val links: List<PendingLink>,
  val removedLink: String? = null,
)

internal object AccessWire {
  private fun JsonTree?.obj() = (this as Obj).also { require(it.members.distinctBy { field -> field.first }.size == it.members.size) }
  private fun parse(raw: String) = JsonTree.parse(raw).obj()
  private fun Obj.present(key: String) = get(key)?.takeUnless { it === JsonTree.Null }
  private fun Obj.text(key: String) = requireNotNull(string(key)).also { require(it.isNotBlank()) }
  private fun Obj.flag(key: String) = (get(key) as JsonTree.Literal).text.toBooleanStrict()
  private fun Obj.number(key: String) = (get(key) as JsonTree.Literal).text.toLong().also { require(it >= 0) }
  private fun Obj.array(key: String) = (get(key) as JsonTree.Arr).items
  private fun Obj.time(key: String) = text(key).let { IsoTime.parse(it, 0, it.length) }.also { require(it != Timestamp.MALFORMED) }
  private fun Obj.permissions(): Set<Permission> {
    val values = present("permissions") ?: present("scopes") ?: return emptySet()
    return (values as JsonTree.Arr).items.mapNotNullTo(linkedSetOf()) { item ->
      val name = (item as JsonTree.Str).value
      Permission.entries.find { it.wire == name }
    }
  }

  fun session(raw: String): AccessGrant = with(parse(raw)) {
    require(flag("authenticated"))
    val held = permissions()
    val effective = held.toMutableSet()
    if (present("permissions") == null && present("auth")?.obj()?.present("serverUpdateScope") == null) {
      if (Permission.Read in held) effective += listOf(Permission.FilesRead, Permission.Diagnostics)
      if (Permission.Operate in held) effective += listOf(
        Permission.Settings, Permission.Providers, Permission.Maintain, Permission.Preview, Permission.SourceControl, Permission.FilesWrite,
      )
      if (Permission.TerminalOperate in held) effective += Permission.TerminalRead
    }
    AccessGrant(effective, held, string("sessionId"))
  }

  private fun Obj.client(): ClientSession {
    val client = get("client").obj()
    return ClientSession(
      text("sessionId"), text("subject"), permissions(), text("method"), client.string("label"),
      client.text("deviceType"), client.string("os"), client.string("browser"), client.string("ipAddress"),
      client.string("userAgent"), time("issuedAt"), time("expiresAt"),
      present("lastConnectedAt")?.let { time("lastConnectedAt") },
      flag("connected"), flag("current"), string("proofKeyThumbprint"),
    )
  }

  private fun Obj.link(): PendingLink? = if (present("connectDeviceRequest") != null) null else PendingLink(
    text("id"), text("subject"), string("label"), permissions(), time("createdAt"), time("expiresAt"),
  )

  fun event(raw: String, previous: AccessSnapshot?): AccessSnapshot = with(parse(raw)) {
    require(number("version") == 1L)
    val revision = number("revision")
    val payload = get("payload").obj()
    val type = text("type")
    if (type == "snapshot") return AccessSnapshot(
      revision, payload.array("clientSessions").map { it.obj().client() },
      payload.array("pairingLinks").mapNotNull { it.obj().link() },
    )
    requireNotNull(previous)
    if (revision <= previous.revision) return previous
    when (type) {
      "clientUpserted", "clientRemoved" -> {
        val id = payload.text("sessionId")
        val next = previous.clients.filterNot { it.id == id }
        AccessSnapshot(revision, if (type == "clientRemoved") next else next + payload.client(), previous.links)
      }
      "pairingLinkUpserted", "pairingLinkRemoved" -> {
        val id = payload.text("id")
        val next = previous.links.filterNot { it.id == id }
        if (type == "pairingLinkRemoved") AccessSnapshot(revision, previous.clients, next, id)
        else AccessSnapshot(revision, previous.clients, next + listOfNotNull(payload.link()))
      }
      else -> error("Unknown access event")
    }
  }

  fun mint(scopes: Set<Permission>): String {
    require(scopes.isNotEmpty())
    return scopes.joinToString(",", """{"scopes":[""", "]}") { JsonWriter.quote(it.wire) }
  }

  fun endpoint(raw: String): Pair<String, Boolean>? = with(parse(raw)) {
    if (text("status") !in setOf("available", "unknown") || text("reachability") == "loopback") return null
    text("httpBaseUrl") to (get("compatibility").obj().text("hostedHttpsApp") == "compatible")
  }

  fun credential(raw: String, endpoint: PairingEndpoint) = with(parse(raw)) {
    PairingSecret(text("id"), text("credential"), time("expiresAt"), endpoint)
  }

  fun revoked(raw: String) = parse(raw).flag("revoked")
  fun linkedAt(raw: String, id: EnvironmentId, expected: Long): String? =
    parse(raw).array("environments").map { it.obj() }.singleOrNull { it.text("environmentId") == id.value }
      ?.takeIf { it.time("linkedAt") == expected }?.text("linkedAt")

  fun ok(raw: String) = parse(raw).flag("ok")
  fun dispatched(raw: String) = parse(raw).number("sequence")

  fun sharingEnabled(raw: String): Boolean = with(parse(raw)) {
    val limits = present("managedPolicy")?.obj()?.present("limits")?.obj()
    val settings = get("settings").obj()
    settings.present("guestSharingEnabled") != null && settings.flag("guestSharingEnabled") &&
      (limits?.present("connect") == null || limits.flag("connect"))
  }

  private fun Obj.guestName() = present("guestName")?.let { text("guestName") }

  fun share(raw: String, threadId: ThreadId): SharedConversation? = with(parse(raw).get("thread").obj()) {
    require(text("id") == threadId.value)
    val share = present("guestShare")?.obj() ?: return null
    SharedConversation(
      threadId, share.text("id"), text("title"), share.guestName(),
      share.present("expiresAt")?.let { share.time("expiresAt") },
    )
  }

  fun guest(raw: String, threadId: ThreadId, title: String): GuestSecret = with(parse(raw)) {
    val share = get("share").obj()
    val url = text("url")
    val host = share.text("host")
    require(url.startsWith("https://$host/guest#") && !PairingLinks.parseUrl(url)?.fragment.isNullOrBlank())
    GuestSecret(SharedConversation(threadId, share.text("id"), title, share.guestName(), share.time("expiresAt")), url)
  }

  fun close(threadId: ThreadId, commandId: String) = JsonWriter.encodeStringMap(
    mapOf("type" to "thread.guest-share.close", "commandId" to commandId, "threadId" to threadId.value),
  )
}
