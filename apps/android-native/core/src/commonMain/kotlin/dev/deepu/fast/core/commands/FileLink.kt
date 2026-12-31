package dev.deepu.fast.core.commands

private const val HEX = "0123456789ABCDEF"
private val bareFiles = setOf(
  "Makefile", "makefile", "GNUmakefile", "Dockerfile", "Containerfile", "Justfile", "justfile", "Rakefile",
  "Gemfile", "Procfile", "Brewfile", "Caddyfile", "Vagrantfile", "Jenkinsfile", "Podfile", "Fastfile",
  "BUILD", "WORKSPACE", "LICENSE", "LICENCE", "COPYING", "NOTICE", "AUTHORS", "CONTRIBUTORS", "CHANGELOG", "README", "CODEOWNERS",
)

internal fun fileLink(path: String) = buildString {
  append('[')
  for (ch in path.substringAfterLast('/').substringAfterLast('\\')) {
    when (ch) {
      '[' -> append("&#91;")
      ']' -> append("&#93;")
      else -> {
        if (ch in "\\*_~&`<") append('\\')
        append(ch)
      }
    }
  }
  append("](")
  val rooted = path.startsWith('/') || path.startsWith('\\') ||
    (path.length >= 3 && path[0].isLetter() && path[1] == ':' && path[2] in "/\\")
  val bare = '/' !in path && path !in bareFiles && (path.lastIndexOf('.') <= 0 || '@' in path)
  if (!rooted && (bare || ':' in path.substringBefore('/') || path.any { it in "\\`~*<>" })) append("./")
  for (byte in path.encodeToByteArray()) {
    val n = byte.toInt() and 255
    val ch = n.toChar()
    if (ch in 'a'..'z' || ch in 'A'..'Z' || ch in '0'..'9' || ch in "-_.!~*';/:@$+,=") append(ch)
    else append('%').append(HEX[n shr 4]).append(HEX[n and 15])
  }
  append(')')
}
