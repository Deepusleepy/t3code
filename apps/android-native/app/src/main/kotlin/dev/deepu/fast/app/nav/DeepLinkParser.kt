package dev.deepu.fast.app.nav

import dev.deepu.fast.app.LaunchRequest
import dev.deepu.fast.core.EnvironmentId
import dev.deepu.fast.core.ItemId
import dev.deepu.fast.core.MessageId
import dev.deepu.fast.core.ProjectId
import dev.deepu.fast.core.ThreadId
import dev.deepu.fast.core.ThreadRef
import dev.deepu.fast.core.auth.PairingLinks
import dev.deepu.fast.core.auth.PairingParse
import java.net.URI
import java.net.URLDecoder

sealed interface DeepLink {
  data class Pairing(val pairingUrl: String) : DeepLink {
    override fun toString() = "Pairing"
  }
  data class Thread(val ref: ThreadRef, val anchor: ThreadAnchor? = null) : DeepLink
  data class NewChat(val prompt: String = "") : DeepLink {
    override fun toString() = "NewChat"
  }
  data class PullRequest(val environment: EnvironmentId, val project: ProjectId, val repository: String, val number: Int, val host: String?) : DeepLink
  data class Issue(val environment: EnvironmentId, val project: ProjectId, val tracker: String, val scope: String, val key: String, val host: String?) : DeepLink
  data object Workflows : DeepLink
  data class WorkflowRun(val environment: EnvironmentId, val runId: String) : DeepLink
  data class Terminal(val ref: ThreadRef, val terminalId: String?) : DeepLink
  data class Files(val ref: ThreadRef, val path: String?) : DeepLink
}

object DeepLinkParser {
  private const val MAX_URL = 32_768
  private const val MAX_PROMPT = 8_000
  private const val MAX_PATH = 4_096
  private const val MAX_ID = 256

  fun parse(raw: String?): DeepLink? {
    if (raw == null || raw.length !in 1..MAX_URL) return null
    return try {
      parse(URI.create(raw))
    } catch (_: IllegalArgumentException) {
      null
    }
  }

  private fun parse(uri: URI): DeepLink? {
    if (uri.scheme != LaunchRequest.SCHEME && uri.scheme != LaunchRequest.OFFICIAL_SCHEME) return null
    if (uri.rawFragment != null || uri.isOpaque) return null
    val route = uri.rawAuthority ?: return null
    val path = uri.rawPath
    if (path.length > MAX_PATH * 3 || path.count { it == '/' } > 128) return null
    val parts = if (path.isEmpty()) emptyList() else path.drop(1).split('/').map {
      URLDecoder.decode(it.replace("+", "%2B"), "UTF-8").also { part -> require(validId(part)) }
    }
    val query = uri.rawQuery
    if (query != null && ('&' in query || '=' !in query)) return null
    val key = query?.substringBefore('=')
    val value = query?.let { URLDecoder.decode(it.substringAfter('='), "UTF-8") }
    if (value != null && (value.isBlank() || unsafe(value, key == "prompt" || key == "text"))) return null
    return when (route) {
      "pair", "connections" -> {
        if (parts.isNotEmpty() && !(route == "connections" && parts == listOf("new"))) return null
        if (key != "pairingUrl" || value == null || value.length > PairingLinks.MAX_LENGTH) return null
        val target = URI.create(value)
        if (target.scheme != "https" && target.scheme != "http" || target.rawUserInfo != null || target.rawAuthority == null) return null
        if (PairingLinks.parse(value) !is PairingParse.Ok) return null
        DeepLink.Pairing(value)
      }
      "new", "new-task" -> when {
        parts.isNotEmpty() -> null
        query == null -> DeepLink.NewChat()
        (key == "prompt" || key == "text") && value != null && value.length <= MAX_PROMPT -> DeepLink.NewChat(value)
        else -> null
      }
      "workflows" -> when {
        query != null -> null
        parts.isEmpty() -> DeepLink.Workflows
        parts.size == 2 -> DeepLink.WorkflowRun(EnvironmentId(parts[0]), parts[1])
        else -> null
      }
      "pull-requests", "issues" -> {
        if (query != null && (key != "host" || value == null || !validHost(value))) return null
        if (route == "issues") {
          if (parts.size != 5) return null
          DeepLink.Issue(EnvironmentId(parts[0]), ProjectId(parts[1]), parts[2], parts[3], parts[4], value)
        } else {
          if (parts.size != 4 || parts[3].any { it !in '0'..'9' }) return null
          val number = parts[3].toIntOrNull()?.takeIf { it > 0 } ?: return null
          DeepLink.PullRequest(EnvironmentId(parts[0]), ProjectId(parts[1]), parts[2], number, value)
        }
      }
      "threads", "terminal", "files" -> {
        if (parts.size < 2) return null
        val ref = ThreadRef(EnvironmentId(parts[0]), ThreadId(parts[1]))
        val section = if (route == "threads") parts.getOrNull(2) else route
        val tail = parts.drop(if (route == "threads") 3 else 2)
        when (section) {
          null -> when {
            query == null -> DeepLink.Thread(ref)
            value == null || !validId(value) -> null
            key == "messageId" || key == "message" -> DeepLink.Thread(ref, ThreadAnchor.Message(MessageId(value)))
            key == "itemId" || key == "item" -> DeepLink.Thread(ref, ThreadAnchor.Item(ItemId(value)))
            else -> null
          }
          "messages", "items" -> {
            val id = tail.singleOrNull() ?: return null
            if (query != null) return null
            DeepLink.Thread(ref, if (section == "messages") ThreadAnchor.Message(MessageId(id)) else ThreadAnchor.Item(ItemId(id)))
          }
          "terminal" -> {
            if (tail.isNotEmpty() || query != null && (key != "terminalId" || value == null || !validId(value))) return null
            DeepLink.Terminal(ref, value)
          }
          "files" -> {
            if (query != null || tail.any { '/' in it || ':' in it || '%' in it }) return null
            val file = tail.joinToString("/")
            if (file.length > MAX_PATH) return null
            DeepLink.Files(ref, file.ifEmpty { null })
          }
          else -> null
        }
      }
      else -> null
    }
  }

  private fun validHost(value: String): Boolean {
    if (value.length > 253) return false
    val uri = URI.create("https://$value")
    return uri.host == value
  }

  internal fun validId(value: String) = value.length in 1..MAX_ID && value.isNotBlank() && '\\' !in value &&
    !unsafe(value, false) && value.split('/').none { it.isEmpty() || it == "." || it == ".." }

  private fun unsafe(value: String, multiline: Boolean) = value.any {
    it == '\uFFFD' || it.category == CharCategory.FORMAT || it.isISOControl() && !(multiline && it in "\t\r\n")
  }
}
