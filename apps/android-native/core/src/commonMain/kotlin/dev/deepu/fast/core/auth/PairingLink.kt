package dev.deepu.fast.core.auth

/** A normalized `scheme://host[:port]` with no path, query or fragment. */
data class Origin(val scheme: String, val host: String, val port: Int?) {
  val value: String
    get() = if (port == null) "$scheme://$host" else "$scheme://$host:$port"

  val webSocketBase: String
    get() = (if (scheme == "https") "wss" else "ws") + value.removePrefix(scheme)

  override fun toString(): String = value

  companion object {
    fun parse(input: String): Origin? = PairingLinks.parseUrl(input.trim())?.origin
  }
}

data class PairingTarget(val origin: Origin, val code: String) {
  override fun toString() = "PairingTarget($origin)"
}

sealed interface PairingParse {
  data class Ok(val target: PairingTarget) : PairingParse

  data class Invalid(val reason: String) : PairingParse
}

internal expect fun asciiHost(host: String): String?

object PairingLinks {
  /**
   * Accepts a direct link (`http://h:3773/pair#token=X`, `https://h/#token=X`), a hosted link that names its host, a QR deep
   * link wrapping either (`t3code://pair?pairingUrl=...`), or an address followed by the code. The target is where the code
   * would go. Nothing longer than [MAX_LENGTH] is read.
   */
  fun parse(input: String): PairingParse {
    if (input.length > MAX_LENGTH) return PairingParse.Invalid("This is too long to be a pairing link.")
    val trimmed = input.trim()
    if (trimmed.isEmpty()) return PairingParse.Invalid("Paste a pairing link, or type the address and code.")
    val parts = trimmed.split(Regex("\\s+"))
    if (parts.size == 2) return parse(parts[0], parts[1])
    if (parts.size > 2) return PairingParse.Invalid("This is not a pairing link.")
    val url = parseUrl(trimmed) ?: return PairingParse.Invalid("This is not a pairing link.")
    val named = if (url.isWeb) url else unwrapped(url) ?: return PairingParse.Invalid("This is not a pairing link.")
    return linked(named)
  }

  private fun unwrapped(link: ParsedUrl): ParsedUrl? {
    if (WRAPPERS[link.scheme] != link.origin.host) return null
    return queryParam(link.query, "pairingUrl")?.let { parseUrl(it.trim()) }?.takeIf { it.isWeb }
  }

  private fun linked(url: ParsedUrl): PairingParse {
    val code = fragmentParam(url.fragment, "token") ?: queryParam(url.query, "token")
    if (code.isNullOrBlank()) return PairingParse.Invalid("There is no pairing code. Make a new link on the host.")
    return target(url, code.trim())
  }

  /** The code goes to [address] itself. A query on it cannot name another destination. */
  fun parse(address: String, code: String): PairingParse {
    if (address.length + code.length > MAX_LENGTH) return PairingParse.Invalid("This is too long to be an address and a code.")
    val url = parseUrl(address.trim()) ?: return PairingParse.Invalid("This address cannot be read. Use one like http://192.168.1.20:3773.")
    if (!url.isWeb) return PairingParse.Invalid("This address cannot be read. Use one like http://192.168.1.20:3773.")
    if (code.isBlank()) return PairingParse.Invalid("There is no pairing code. Make a new link on the host.")
    if (url.origin.isHostedApp) return PairingParse.Invalid("This link does not name its host. Make a new link on the host.")
    return PairingParse.Ok(PairingTarget(url.origin, code.trim()))
  }

  private fun target(url: ParsedUrl, code: String): PairingParse {
    val backend = queryParam(url.query, "host")
    val origin = when {
      backend != null -> {
        val parsed = parseUrl(backend.trim()) ?: return PairingParse.Invalid("This link names a host that cannot be read.")
        if (!parsed.isWeb || parsed.origin.isHostedApp) return PairingParse.Invalid("This link names a host that cannot be read.")
        parsed.origin
      }
      url.origin.isHostedApp -> return PairingParse.Invalid("This link does not name its host. Make a new link on the host.")
      else -> url.origin
    }
    return PairingParse.Ok(PairingTarget(origin, code))
  }

  private const val HOSTED_APP = "app.t3.codes"
  const val MAX_LENGTH = 4_096

  /** The links that carry a pairing link into an app: this app's own, and those of each official app. */
  private val WRAPPERS = listOf("t3code", "t3code-dev", "t3code-preview", "t3nitro", "t3nitro-dev").associateWith { "pair" } + ("deepufast" to "connections")

  private val Origin.isHostedApp: Boolean
    get() = host.removeSuffix(".") == HOSTED_APP

  data class ParsedUrl(val scheme: String, val origin: Origin, val query: String?, val fragment: String?) {
    val isWeb: Boolean
      get() = scheme == "http" || scheme == "https"
  }

  fun parseUrl(raw: String): ParsedUrl? {
    if (raw.isEmpty()) return null
    val schemeEnd = raw.indexOf("://")
    val explicitScheme = schemeEnd > 0 && raw.substring(0, schemeEnd).all { it.isLetterOrDigit() || it == '+' || it == '-' || it == '.' }
    val scheme =
      if (!explicitScheme) null
      else when (val named = raw.substring(0, schemeEnd).lowercase()) {
        "ws" -> "http"
        "wss" -> "https"
        else -> named
      }
    var rest = if (explicitScheme) raw.substring(schemeEnd + 3) else raw
    var fragment: String? = null
    rest.indexOf('#').takeIf { it >= 0 }?.let {
      fragment = rest.substring(it + 1)
      rest = rest.substring(0, it)
    }
    var query: String? = null
    rest.indexOf('?').takeIf { it >= 0 }?.let {
      query = rest.substring(it + 1)
      rest = rest.substring(0, it)
    }
    val authority = rest.substringBefore('/')
    if (scheme != null && scheme != "http" && scheme != "https") {
      return ParsedUrl(scheme, Origin(scheme, authority.lowercase(), null), query, fragment)
    }
    if ('@' in authority || '\\' in authority || '%' in authority) return null
    val hostPort = authority
    var host: String
    val port: Int?
    if (hostPort.startsWith("[")) {
      val close = hostPort.indexOf(']')
      if (close < 0) return null
      host = hostPort.substring(0, close + 1).lowercase()
      val after = hostPort.substring(close + 1)
      port = if (after.startsWith(":")) after.substring(1).toIntOrNull() ?: return null else if (after.isEmpty()) null else return null
    } else {
      val colon = hostPort.lastIndexOf(':')
      if (colon >= 0) {
        host = hostPort.substring(0, colon).lowercase()
        port = hostPort.substring(colon + 1).toIntOrNull() ?: return null
      } else {
        host = hostPort.lowercase()
        port = null
      }
    }
    if (host.isEmpty() || host.any { it.isWhitespace() || it.isISOControl() } || port != null && port !in 1..65535) return null
    if (host.startsWith("[")) {
      if (':' !in host || host.substring(1, host.lastIndex).any { it !in "0123456789abcdef:." }) return null
    } else {
      if (host.any { it.code > 127 }) host = asciiHost(host)?.lowercase() ?: return null
      if (host.removeSuffix(".").split('.').any { it.isEmpty() || it.any { c -> c !in 'a'..'z' && c !in '0'..'9' && c != '-' && c != '_' } }) return null
    }
    val resolvedScheme = scheme ?: if (isIpLiteral(host) || host == "localhost") "http" else "https"
    val defaultPort = if (resolvedScheme == "https") 443 else 80
    return ParsedUrl(resolvedScheme, Origin(resolvedScheme, host, port?.takeIf { it != defaultPort }), query, fragment)
  }

  private fun isIpLiteral(host: String): Boolean =
    host.startsWith("[") || host.split('.').let { parts -> parts.size == 4 && parts.all { p -> p.toIntOrNull()?.let { it in 0..255 } == true } }

  private fun fragmentParam(fragment: String?, name: String): String? = queryParam(fragment, name)

  private fun queryParam(query: String?, name: String): String? {
    if (query.isNullOrEmpty()) return null
    for (pair in query.split('&')) {
      val key = percentDecode(pair.substringBefore('='))
      if (key == name) return percentDecode(pair.substringAfter('=', ""))
    }
    return null
  }

  fun percentDecode(value: String): String {
    if ('%' !in value) return value
    val out = ByteArrayBuilder()
    var index = 0
    var segmentStart = 0
    while (index < value.length) {
      val hex = if (value[index] == '%' && index + 2 < value.length + 1 && index + 3 <= value.length) value.substring(index + 1, index + 3).toIntOrNull(16) else null
      if (hex != null) {
        out.append(value.substring(segmentStart, index).encodeToByteArray())
        out.append(byteArrayOf(hex.toByte()))
        index += 3
        segmentStart = index
      } else {
        index += 1
      }
    }
    out.append(value.substring(segmentStart).encodeToByteArray())
    return out.toByteArray().decodeToString()
  }

  private class ByteArrayBuilder {
    private var buffer = ByteArray(64)
    private var size = 0

    fun append(bytes: ByteArray) {
      if (size + bytes.size > buffer.size) buffer = buffer.copyOf(maxOf(buffer.size * 2, size + bytes.size))
      bytes.copyInto(buffer, size)
      size += bytes.size
    }

    fun toByteArray(): ByteArray = buffer.copyOf(size)
  }

  fun formEncode(value: String): String = buildString {
    for (byte in value.encodeToByteArray()) {
      val code = byte.toInt() and 0xff
      val char = code.toChar()
      when {
        char.isLetterOrDigit() && code < 128 -> append(char)
        char == '-' || char == '_' || char == '.' || char == '*' -> append(char)
        char == ' ' -> append('+')
        else -> {
          append('%')
          append("0123456789ABCDEF"[code shr 4])
          append("0123456789ABCDEF"[code and 0xf])
        }
      }
    }
  }
}
