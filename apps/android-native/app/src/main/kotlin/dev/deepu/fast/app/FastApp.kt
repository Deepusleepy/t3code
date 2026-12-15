package dev.deepu.fast.app

import android.app.Application
import dev.deepu.fast.app.fake.FakeClient
import dev.deepu.fast.core.FastClient

enum class ClientKind {
  Fake,
  Real;

  companion object {
    fun parse(raw: String?): ClientKind? = entries.firstOrNull { it.name.equals(raw, ignoreCase = true) }
  }
}

class FastApp : Application() {
  private var created: FastClient? = null

  fun client(requested: ClientKind?): FastClient =
    created ?: create(requested ?: ClientKind.parse(BuildConfig.DEFAULT_CLIENT) ?: ClientKind.Fake).also { created = it }

  private fun create(kind: ClientKind): FastClient =
    when (kind) {
      ClientKind.Fake -> FakeClient()
      ClientKind.Real -> error("The real client (DefaultFastClient) lands with the native/sync branch")
    }
}
