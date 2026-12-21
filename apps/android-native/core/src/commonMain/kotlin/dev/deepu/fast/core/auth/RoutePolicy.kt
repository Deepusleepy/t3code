package dev.deepu.fast.core.auth

import dev.deepu.fast.core.runtime.RouteKind

internal fun routeAddress(input: String): Origin? {
  val raw = input.trim().removeSuffix("/")
  val authority = raw.substringAfter("://")
  if (authority.any { it in "/?#" }) return null
  val origin = Origin.parse(raw) ?: return null
  if (origin.scheme != "http" && origin.scheme != "https") return null
  val host = origin.host
  if (host.startsWith("[")) {
    if (':' !in host || host.substring(1, host.lastIndex).any { it !in "0123456789abcdef:." }) return null
  } else if (host.removeSuffix(".").split('.').any { it.isEmpty() || it.any { c -> c !in 'a'..'z' && c !in '0'..'9' && c != '-' && c != '_' } }) return null
  return origin
}

internal val Origin.kind: RouteKind
  get() {
    val name = host.removeSuffix(".")
    if (name.endsWith(".ts.net") || name.startsWith("[fd7a:115c:a1e0:")) return RouteKind.Tailnet
    if (name.endsWith(".local") || '.' !in name || name.startsWith("192.168.") || name.startsWith("10.") ||
      name.startsWith("172.") && name.substringAfter('.').substringBefore('.').toIntOrNull() in 16..31) return RouteKind.Lan
    return if (scheme == "https") RouteKind.Tunnel else RouteKind.Other
  }

internal fun Origin.allows(route: Origin) = route.scheme == "https" || route.scheme == "http" && (scheme == "http" || route.kind == RouteKind.Tailnet)

internal class WrongHost : Exception()
internal class Downgrade : Exception()
