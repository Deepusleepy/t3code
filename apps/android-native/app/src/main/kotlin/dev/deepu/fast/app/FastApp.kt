package dev.deepu.fast.app

import android.app.Application
import dev.deepu.fast.core.runtime.T3Core

class FastApp : Application() {
  lateinit var core: T3Core
    private set

  lateinit var activities: StartedActivities
    private set

  override fun onCreate() {
    super.onCreate()
    val core = CoreFactory.create(this)
    this.core = core
    activities = StartedActivities(core::lifecycle).also(::registerActivityLifecycleCallbacks)
    core.start()
  }
}
