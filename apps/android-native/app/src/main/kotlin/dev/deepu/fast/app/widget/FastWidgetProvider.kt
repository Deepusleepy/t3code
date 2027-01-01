package dev.deepu.fast.app.widget

import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.content.Context
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.asExecutor

class FastWidgetProvider : AppWidgetProvider() {
  override fun onDisabled(context: Context) {
    WidgetSnapshotStore.stopObserving(context)
    WidgetSnapshotStore.clearSnapshot(context)
  }

  override fun onUpdate(context: Context, appWidgetManager: AppWidgetManager, appWidgetIds: IntArray) {
    val pending = goAsync()
    Dispatchers.IO.asExecutor().execute {
      try {
        WidgetSnapshotStore.refresh(context, appWidgetManager, appWidgetIds)
      } finally {
        pending.finish()
      }
    }
  }
}
