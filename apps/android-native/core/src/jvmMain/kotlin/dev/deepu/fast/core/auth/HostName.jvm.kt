package dev.deepu.fast.core.auth

import java.net.IDN

internal actual fun asciiHost(host: String): String? = try {
  IDN.toASCII(host)
} catch (_: IllegalArgumentException) {
  null
}
