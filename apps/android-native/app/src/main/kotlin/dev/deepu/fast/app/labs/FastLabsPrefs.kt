package dev.deepu.fast.app.labs

import android.content.Context
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.compositionLocalOf
import dev.deepu.fast.app.theme.DevicePrefs
import dev.deepu.fast.app.theme.defaultOn
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred

@Immutable
data class FastLabsState(
  val inboxEnabled: Boolean = true,
  val quickComposeEnabled: Boolean = true,
) {
  companion object {
    val Default = FastLabsState()
  }
}

val LocalFastLabs = compositionLocalOf { FastLabsState.Default }

internal class FastLabsPrefs(context: Context, scope: CoroutineScope, firstFrame: Deferred<Unit>?) :
  DevicePrefs<FastLabsState>(
    context, "fastLabs", FastLabsState.Default, scope, firstFrame,
    read = { FastLabsState(it.defaultOn("inboxEnabled"), it.defaultOn("quickComposeEnabled")) },
    write = {
      putBoolean("inboxEnabled", it.inboxEnabled)
      putBoolean("quickComposeEnabled", it.quickComposeEnabled)
    },
  )

@Immutable
internal data class ExperimentalState(
  val warningDismissed: Boolean = false,
  val earlyAccessUnlocked: Boolean = false,
  val foldBackgroundUpdates: Boolean = false,
)

internal class ExperimentalPrefs(context: Context, scope: CoroutineScope, firstFrame: Deferred<Unit>?) :
  DevicePrefs<ExperimentalState>(
    context, "experiments", ExperimentalState(), scope, firstFrame,
    read = {
      ExperimentalState(it["warningDismissed"] == true, it["earlyAccessUnlocked"] == true, it["foldBackgroundUpdates"] == true)
    },
    write = {
      putBoolean("warningDismissed", it.warningDismissed)
      putBoolean("earlyAccessUnlocked", it.earlyAccessUnlocked)
      putBoolean("foldBackgroundUpdates", it.foldBackgroundUpdates)
    },
  )
