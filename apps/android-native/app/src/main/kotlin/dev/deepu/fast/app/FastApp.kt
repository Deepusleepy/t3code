package dev.deepu.fast.app

import android.app.Application
import dev.deepu.fast.app.pair.Pairings
import dev.deepu.fast.core.runtime.T3Core
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob

class FastApp : Application() {
  lateinit var core: T3Core
    private set

  lateinit var activities: StartedActivities
    private set

  lateinit var pairings: Pairings
    private set

  override fun onCreate() {
    super.onCreate()
    val core = CoreFactory.create(this)
    this.core = core
    pairings = Pairings(core, CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate))
    activities = StartedActivities(core::lifecycle).also(::registerActivityLifecycleCallbacks)
    core.start()
  }
}
