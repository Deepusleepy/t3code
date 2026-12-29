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

  internal fun allows(scope: String): Boolean = scopes.let { it.isEmpty() || scope in it }

  val remembersProjectApprovals: Boolean
    get() = allows(SETTINGS_WRITE)

  private companion object {
    const val SETTINGS_WRITE = "settings:write"
  }
}
