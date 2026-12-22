package dev.deepu.fast.core.files

/** A file a message names, as it was written. [line] and [endLine] count from 1. */
data class FileLink(val path: String, val line: Int? = null, val endLine: Int? = null)

/** Tells files from web addresses in what agents write, by the official apps' rules. */
object FileLinks {
  private val POSITION = Regex("""(?::(\d+)(?::\d+|-(\d+))?|#[Ll](\d+)(?:[Cc]\d+)?(?:-[Ll]?(\d+)(?:[Cc]\d+)?)?)$""")
  private val SCHEME = Regex("""^[A-Za-z][A-Za-z0-9+.-]*:(.*)$""")
  private val POSITION_ONLY = Regex("""^\d+(?::\d+|-\d+)?$""")
  private val DRIVE = Regex("""^[A-Za-z]:[\\/].*""")

  /** What nothing climbs above: a drive, a network share, or `/`. */
  private val TOP = Regex("""^(?:[A-Za-z]:/|//[^/]+/[^/]+(?:/|$)|//?)""")
  private val EXTENSION = Regex("""\.[A-Za-z0-9_-]+$""")
  private val VERSION_END = Regex("""\d\.\d[^.]*$""")
  private val NUMBERS = Regex("""^\d+(?:\.\d+)+$""")
  private val SHELL_VARIABLE = Regex("""^\$[A-Z_][A-Z0-9_]*[\\/].*""")
  private val ELIDED = Regex("""(?:^|[\\/])(?:\.{3,}|…)(?:[\\/]|$)""")
  private val ROOT_ONLY = Regex("""^(?:~/|\.{1,2}/|/|[A-Za-z]:[\\/]|\\\\)$""")

  private val PLAIN_NAMES =
    setOf(
      "Makefile", "makefile", "GNUmakefile", "Dockerfile", "Containerfile", "Justfile", "justfile", "Rakefile", "Gemfile", "Procfile", "Brewfile", "Caddyfile",
      "Vagrantfile", "Jenkinsfile", "Podfile", "Fastfile", "Appfile", "Pipfile", "Tiltfile", "Earthfile", "Snakefile", "Dangerfile", "Guardfile", "Capfile",
      "Cartfile", "Berksfile", "BUILD", "WORKSPACE", "LICENSE", "LICENCE", "COPYING", "NOTICE", "AUTHORS", "CONTRIBUTORS", "CHANGELOG", "README", "CODEOWNERS",
    )

  /** In code, `/compact` is a command and `/api/users` a route, so an absolute path counts only under a folder hosts keep files in. */
  private val HOST_FOLDERS =
    setOf(
      "Users", "home", "tmp", "var", "etc", "opt", "mnt", "Volumes", "private", "root", "usr", "bin", "sbin", "lib", "lib64", "srv", "dev", "proc", "sys",
      "run", "boot", "media", "workspace", "workspaces",
    )

  private val HOST_ENDINGS =
    setOf(
      "com", "net", "org", "io", "dev", "app", "ai", "co", "edu", "gov", "mil", "info", "biz", "xyz", "me", "tv", "gg", "chat", "cloud", "site", "online",
      "tech", "store", "link",
    )

  /** The file a Markdown link to [url] opens, or null when the link leads anywhere else. */
  fun ofUrl(url: String): FileLink? {
    val trimmed = url.trim()
    if (trimmed.isEmpty() || trimmed.startsWith('#') || trimmed.startsWith('?') || trimmed.startsWith("//")) return null
    if (trimmed.startsWith("file:", ignoreCase = true)) return ofFileUrl(trimmed)
    if (!DRIVE.matches(trimmed)) SCHEME.find(trimmed)?.let { if (!POSITION_ONLY.matches(it.groupValues[1])) return null }
    val link = positioned(trimmed)
    val path = decoded(link.path.substringBefore('#').substringBefore('?'))
    if (path.isEmpty() || ROOT_ONLY.matches(path)) return null
    if (!isRooted(path)) {
      if (looksLikeHost(path.substringBefore('/'))) return null
      if ('/' !in path && !EXTENSION.containsMatchIn(path) && path !in PLAIN_NAMES) return null
    }
    return link.copy(path = path)
  }

  /** The file a piece of inline code names, or null when it is any other code. */
  fun ofCode(code: String): FileLink? {
    if (code.length !in 3..MAX_CODE_PATH || !mayName(code)) return null
    val link = positioned(code)
    val path = link.path
    if (path.isEmpty() || '#' in path || '?' in path || ELIDED.containsMatchIn(path) || ROOT_ONLY.matches(path) || SHELL_VARIABLE.matches(path)) return null
    if (path.startsWith('/')) return link.takeIf { path.substring(1).substringBefore('/') in HOST_FOLDERS && path.indexOf('/', 1) > 0 }
    if (isRooted(path)) return link
    val hasPosition = link.path.length != code.length
    if (path.endsWith('/') || path.any { it in "&',!%*=:;|\"{}" }) return null
    if (looksLikeHost(path.substringBefore('/'))) return null
    val name = path.substringAfterLast('/')
    if (VERSION_END.containsMatchIn(name)) return null
    if (!hasPosition && '/' !in path) return null
    return link.takeIf { EXTENSION.containsMatchIn(name) || name in PLAIN_NAMES }
  }

  /**
   * Where [path] lies for a workspace at [root]: relative to it when inside, and absolute, or under `~` when [home] is not
   * known, when outside. Null when it climbs above every folder. On hosts where a link decides what `..` leads to, a path
   * that needs one to leave the workspace keeps it for the host to follow.
   */
  fun placeIn(root: String, home: String?, path: String): String? {
    val windows = isWindows(root)
    val written = if (windows) path.replace('\\', '/') else path
    val base = root.replace('\\', '/').trimEnd('/')
    var isAbsolute = true
    val whole =
      when {
        written.startsWith("~/") -> "${(home ?: homeOf(base) ?: return written).replace('\\', '/').trimEnd('/')}/${written.substring(2)}"
        isRooted(written) && !written.startsWith("./") && !written.startsWith("../") -> written.replace('\\', '/')
        else -> "$base/$written".also { isAbsolute = false }
      }
    val climbs = !windows && ".." in whole.split('/')
    if (climbs && isAbsolute) return whole
    val clean = collapsed(whole) ?: return null
    if (clean.length > base.length + 1 && clean.startsWith(base, ignoreCase = windows) && clean[base.length] == '/') return clean.substring(base.length + 1)
    return if (climbs) whole else clean
  }

  /** Whether [path], as [placeIn] answers it, is inside the workspace. */
  fun isInside(path: String): Boolean = !path.startsWith('/') && !path.startsWith("~/") && !DRIVE.matches(path)

  /** [path] as the host names it, for a path [placeIn] answered. */
  fun absolute(root: String, path: String): String = if (isInside(path)) "${root.trimEnd('/', '\\')}/$path" else path

  private fun ofFileUrl(url: String): FileLink? {
    val rest = url.substring("file:".length)
    val path = if (rest.startsWith("//")) rest.substring(2).let { if (it.startsWith("localhost/", ignoreCase = true)) it.substring("localhost".length) else it } else rest
    if (!path.startsWith('/')) return null
    val link = positioned(path)
    val clean = decoded(link.path.substringBefore('#').substringBefore('?'))
    return link.copy(path = if (DRIVE.matches(clean.drop(1))) clean.drop(1) else clean).takeIf { clean.length > 1 }
  }

  private fun positioned(text: String): FileLink {
    val match = POSITION.find(text) ?: return FileLink(text)
    val groups = match.groupValues
    val line = groups[1].ifEmpty { groups[3] }.toIntOrNull()?.takeIf { it > 0 }
    val endLine = groups[2].ifEmpty { groups[4] }.toIntOrNull()
    return FileLink(text.substring(0, match.range.first), line, endLine?.takeIf { line != null && it > line })
  }

  private fun mayName(code: String): Boolean {
    var hint = false
    for (char in code) {
      if (char == ' ' || char == '\n' || char == '\t' || char == '`' || char == '<' || char == '>') return false
      if (char == '/' || char == '\\' || char == '.' || char == ':' || char == '#') hint = true
    }
    return hint && "://" !in code
  }

  private fun looksLikeHost(segment: String): Boolean {
    if (segment.startsWith('.')) return false
    if (segment.equals("localhost", ignoreCase = true) || NUMBERS.matches(segment)) return true
    return '.' in segment && segment.substringAfterLast('.').lowercase() in HOST_ENDINGS
  }

  private fun isRooted(path: String): Boolean = path.startsWith('/') || path.startsWith("~/") || path.startsWith("./") || path.startsWith("../") || DRIVE.matches(path)

  private fun isWindows(root: String): Boolean = DRIVE.matches(root) || root.startsWith("\\\\")

  private fun homeOf(base: String): String? {
    val parts = base.split('/')
    return when {
      parts.getOrNull(1) == "root" -> "/root"
      parts.size > 2 && (parts[1] == "Users" || parts[1] == "home") -> parts.take(3).joinToString("/")
      else -> null
    }
  }

  private fun collapsed(path: String): String? {
    val lead = TOP.find(path)?.value.orEmpty()
    val parts = ArrayList<String>()
    for (part in path.substring(lead.length).split('/')) {
      when (part) {
        "", "." -> Unit
        ".." -> if (parts.isEmpty()) return null else parts.removeAt(parts.lastIndex)
        else -> parts += part
      }
    }
    return lead + parts.joinToString("/")
  }

  private fun decoded(text: String): String {
    if ('%' !in text) return text
    val bytes = ArrayList<Byte>(text.length)
    val source = text.encodeToByteArray()
    var index = 0
    while (index < source.size) {
      val value = if (source[index] == '%'.code.toByte() && index + 2 < source.size) text16(source[index + 1], source[index + 2]) else -1
      if (value >= 0) {
        bytes += value.toByte()
        index += 3
      } else {
        bytes += source[index++]
      }
    }
    return try {
      bytes.toByteArray().decodeToString(throwOnInvalidSequence = true)
    } catch (invalid: CharacterCodingException) {
      text
    }
  }

  private fun text16(high: Byte, low: Byte): Int {
    val upper = high.toInt().toChar().digitToIntOrNull(16) ?: return -1
    val lower = low.toInt().toChar().digitToIntOrNull(16) ?: return -1
    return upper * 16 + lower
  }

  private const val MAX_CODE_PATH = 512
}
