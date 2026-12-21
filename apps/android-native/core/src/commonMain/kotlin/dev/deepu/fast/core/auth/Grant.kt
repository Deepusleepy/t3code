package dev.deepu.fast.core.auth

import kotlin.concurrent.Volatile

/**
 * What the credential a host was paired with lets this client do, learned when the credential is
 * first read to connect. Until then, and for a credential that names no scopes, nothing is withheld:
 * the host judges every command either way.
 */
class Grant {
  @Volatile private var scopes: Set<String> = emptySet()

  fun learn(scopes: List<String>) {
    this.scopes = scopes.toSet()
  }

  val remembersProjectApprovals: Boolean
    get() = scopes.let { it.isEmpty() || SETTINGS_WRITE in it }

  val writesFiles: Boolean
    get() = scopes.let { it.isEmpty() || FILESYSTEM_WRITE in it }

  private companion object {
    const val SETTINGS_WRITE = "settings:write"
    const val FILESYSTEM_WRITE = "filesystem:write"
  }
}
