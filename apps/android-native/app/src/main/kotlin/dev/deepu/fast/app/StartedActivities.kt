package dev.deepu.fast.app

import android.app.Activity
import android.app.Application
import android.os.Bundle
import androidx.compose.runtime.IntState
import androidx.compose.runtime.mutableIntStateOf
import dev.deepu.fast.core.runtime.AppLifecycle

class StartedActivities(private val onEdge: (AppLifecycle) -> Unit) : Application.ActivityLifecycleCallbacks {
  private var started = 0
  private var changing = 0
  private val frontCount = mutableIntStateOf(0)

  val fronts: IntState
    get() = frontCount

  override fun onActivityStarted(activity: Activity) {
    if (changing > 0) {
      changing--
      return
    }
    if (started++ == 0) {
      frontCount.intValue++
      onEdge(AppLifecycle.Foreground)
    }
  }

  override fun onActivityStopped(activity: Activity) {
    if (activity.isChangingConfigurations) {
      changing++
      return
    }
    if (--started == 0) onEdge(AppLifecycle.Background)
  }

  override fun onActivityCreated(activity: Activity, savedInstanceState: Bundle?) = Unit

  override fun onActivityResumed(activity: Activity) = Unit

  override fun onActivityPaused(activity: Activity) = Unit

  override fun onActivitySaveInstanceState(activity: Activity, outState: Bundle) = Unit

  override fun onActivityDestroyed(activity: Activity) = Unit
}
