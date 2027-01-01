package dev.deepu.fast.core.peers

import dev.deepu.fast.core.EnvironmentId
import dev.deepu.fast.core.admin.*
import dev.deepu.fast.core.auth.routeAddress
import dev.deepu.fast.core.domain.PeerRequest
import dev.deepu.fast.core.wire.JsonReader
import dev.deepu.fast.core.wire.JsonWriter.quote
import kotlin.time.Clock
import kotlin.time.ExperimentalTime

enum class PeerAccess(val wire: String, val label: String) {
  Read("read-only", "Read only"),
  Supervised("approval-required", "Ask for approval"),
  Edits("auto-accept-edits", "Allow edits"),
  Auto("auto", "Auto"),
  Full("full-access", "Full access"),
}

enum class PeerAnswer(val message: String) {
  Linked("Computer linked."),
  Declined("Link request declined."),
  Cancelled("Link request cancelled."),
  Rejected("The link was rejected. Ask for a new request."),
  Failed("Couldn’t link the computer. Check the connection and ask for a new link request.");

  companion object {
    fun from(status: String?) = when (status) {
      "linked" -> Linked
      "declined" -> Declined
      "cancelled" -> Cancelled
      "rejected" -> Rejected
      "failed" -> Failed
      else -> null
    }
  }
}

enum class PeerStatus { Reachable, Unreachable, Expired }

data class PeerLink(
  val id: EnvironmentId,
  val label: String,
  val access: PeerAccess,
  val status: PeerStatus,
  val urls: List<String>,
)

fun validPeerAddress(raw: String) = peerAddress(raw.trim()) != null

internal fun peerAddress(raw: String): String? {
  if (!raw.startsWith("https://") && !raw.startsWith("http://")) return null
  return routeAddress(raw)?.value
}

internal fun Fields.urls() = getValue("urls").elements().mapNotNull { peerAddress(JsonReader(it).readString()) }.distinct()

internal fun readLinks(json: String) = json.fields("links").getValue("links").elements().map { raw ->
  val data = raw.fields("environmentId", "label", "access", "status", "urls")
  val id = data.required("environmentId")
  PeerLink(EnvironmentId(id), data.text("label")?.ifBlank { id } ?: id,
    PeerAccess.entries.single { it.wire == data.text("access") },
    when (data.required("status")) {
      "reachable" -> PeerStatus.Reachable
      "unreachable" -> PeerStatus.Unreachable
      "expired" -> PeerStatus.Expired
      else -> throw AdminFailure(AdminProblem.Invalid)
    }, data.urls())
}.also { require(it.distinctBy(PeerLink::id).size == it.size) }

internal fun PeerRequest.answer(answer: String) = obj(
  "threadId" to quote(threadId.value), "turnItemId" to quote(itemId.value), "answer" to answer,
)

internal fun PeerLink.relinkPayload(code: String) = buildMap {
  put("url", quote(urls.first()))
  if (urls.size > 1) put("alternateUrls", urls.drop(1).joinToString(",", "[", "]") { quote(it) })
  put("expectedEnvironmentId", quote(id.value))
  put("access", quote(access.wire))
  put("pairingCode", quote(code))
}.json()

@OptIn(ExperimentalTime::class)
internal fun Fields.pairingCode(peer: PeerLink): String {
  if (required("environmentId") != peer.id.value) throw AdminFailure(AdminProblem.Invalid)
  if (required("type") != "credential") throw AdminFailure(AdminProblem.Failed)
  val expiry = JsonReader(getValue("expiresAt")).readTimestamp()
  if (expiry.epochMs <= Clock.System.now().toEpochMilliseconds()) throw AdminFailure(AdminProblem.Invalid)
  return required("credential")
}
