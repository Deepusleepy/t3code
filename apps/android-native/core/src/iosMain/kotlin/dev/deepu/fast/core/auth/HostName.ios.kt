package dev.deepu.fast.core.auth

import platform.Foundation.NSURLComponents

internal actual fun asciiHost(host: String): String? =
  NSURLComponents().apply {
    scheme = "https"
    this.host = host
  }.URL?.host
