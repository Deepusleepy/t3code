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
  data class Thread(val ref: ThreadRef, val anchor: ThreadAnchor? = null, val prompt: String? = null) : DeepLink {
    override fun toString() = "Thread"
  }
  data class NewChat(
    val prompt: String = "",
    val project: ProjectId? = null,
    val repo: String? = null,
    val provider: String? = null,
    val model: String? = null,
  ) : DeepLink {
    override fun toString() = "NewChat"
  }
  data class PullRequest(val environment: EnvironmentId, val project: ProjectId, val repository: String, val number: Int, val host: String?) : DeepLink
  data class Issue(val environment: EnvironmentId, val project: ProjectId, val tracker: String, val scope: String, val key: String, val host: String?) : DeepLink
  data object Settings : DeepLink
  data object Connect : DeepLink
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
    val pairing = route == "pair" || route == "connections"
    val path = if (pairing) uri.rawPath.trimEnd('/') else uri.rawPath
    if (path.length > MAX_PATH * 3 || path.count { it == '/' } > 128) return null
    val parts = if (path.isEmpty()) emptyList() else path.drop(1).split('/').map {
      URLDecoder.decode(it.replace("+", "%2B"), "UTF-8").also { part -> require(validId(part)) }
    }
    val query = if (pairing) uri.rawQuery?.splitToSequence('&')?.singleOrNull { it.startsWith("pairingUrl=") } else uri.rawQuery
    if (route == "threads" && parts.getOrNull(2) in listOf("app", "apps", "device", "devices")) {
      return DeepLink.Thread(ThreadRef(EnvironmentId(parts[0]), ThreadId(parts[1])))
    }
    if (route == "new" || route == "new-task") return if (parts.isEmpty()) newChat(query) else null
    if (query != null && ('&' in query || '=' !in query)) return null
    val key = query?.substringBefore('=')
    val value = query?.let { parameter(it) }
    return when (route) {
      "pair", "connections" -> {
        if (parts.isNotEmpty() && !(route == "connections" && parts == listOf("new"))) return null
        if (key != "pairingUrl" || value == null || value.length > PairingLinks.MAX_LENGTH) return null
        val target = URI.create(value)
        if (target.scheme != "https" && target.scheme != "http" || target.rawUserInfo != null || target.rawAuthority == null) return null
        if (PairingLinks.parse(value) !is PairingParse.Ok) return null
        DeepLink.Pairing(value)
      }
      "settings" -> DeepLink.Settings.takeIf { query == null }
      "connect" -> DeepLink.Connect.takeIf { parts.isEmpty() && query == null }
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
            key == "prompt" || key == "text" -> DeepLink.Thread(ref, prompt = value)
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
            if (tail.isNotEmpty() || parts[1] != parts[1].trim()) return null
            if (query != null && (key != "terminalId" || value == null || value != value.trim() ||
                value.length > 128 || !validId(value))) return null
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

  private fun parameter(pair: String): String {
    val key = pair.substringBefore('=')
    val prompt = key == "prompt" || key == "text"
    val value = URLDecoder.decode(pair.substringAfter('=', ""), "UTF-8")
    require(value.isNotBlank() && (!prompt || value.length <= MAX_PROMPT) && !value.hasUnsafeCharacters(prompt))
    return value
  }

  private fun newChat(query: String?): DeepLink.NewChat? {
    if (query == null) return DeepLink.NewChat()
    val params = mutableMapOf<String, String>()
    for (pair in query.splitToSequence('&')) {
      val key = pair.substringBefore('=').let { if (it == "text") "prompt" else it }
      val value = parameter(pair)
      when (key) {
        "prompt" -> Unit
        "project", "provider", "model" -> if (!validId(value)) return null
        "repo" -> if (!validRepository(value)) return null
        else -> return null
      }
      if (params.put(key, value) != null) return null
    }
    if ("project" in params && "repo" in params) return null
    return DeepLink.NewChat(
      prompt = params["prompt"] ?: return null,
      project = params["project"]?.let(::ProjectId),
      repo = params["repo"],
      provider = params["provider"]?.lowercase(),
      model = params["model"],
    )
  }

  private fun validRepository(value: String): Boolean {
    if (!value.startsWith("https://")) return ':' !in value && validId(value)
    val uri = URI.create(value)
    return uri.host != null && uri.rawUserInfo == null && uri.rawQuery == null && uri.rawFragment == null &&
      validId(uri.path.removePrefix("/"))
  }

  private fun validHost(value: String): Boolean {
    if (value.length > 253) return false
    val uri = URI.create("https://$value")
    return uri.host == value
  }

  internal fun validId(value: String) = value.length in 1..MAX_ID && value.isNotBlank() && '\\' !in value &&
    !value.hasUnsafeCharacters() && value.split('/').none { it.isEmpty() || it == "." || it == ".." }
}

internal fun String.hasUnsafeCharacters(multiline: Boolean = false) = codePoints().anyMatch { point ->
  point == 0xFFFD || point in 0xD800..0xDFFF || point in 0xE0000..0xE0FFF ||
    point == 0x034F || point in 0x115F..0x1160 || point in 0x17B4..0x17B5 || point in 0x180B..0x180F ||
    point in 0x2060..0x206F || point == 0x3164 || point in 0xFE00..0xFE0D || point == 0xFFA0 ||
    point in 0xFFF0..0xFFFB ||
    Character.getType(point) == Character.FORMAT.toInt() ||
    Character.isISOControl(point) && !(multiline && point == '\n'.code)
}
