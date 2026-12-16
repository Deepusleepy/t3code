package dev.deepu.fast.app

import android.app.Application
import dev.deepu.fast.core.runtime.T3Core

object CoreFactory {
  fun create(app: Application): T3Core = realCore(app)
}
