package dev.deepu.fast.app.settings

import android.content.Context
import dev.deepu.fast.app.FastApp
import dev.deepu.fast.app.diagnostics.LocalDiagnostics
import dev.deepu.fast.app.theme.FontChoice
import dev.deepu.fast.app.theme.ThemeMode
import dev.deepu.fast.app.theme.ThemePalette
import dev.deepu.fast.app.labs.FastLabsState
import dev.deepu.fast.app.theme.DevicePrefs
import dev.deepu.fast.app.theme.defaultOn
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred

enum class TextSize(val sp: Int) { Compact(14), Default(16), Large(18) }

data class AppearanceState(
  val mode: ThemeMode = ThemeMode.System,
  val palette: ThemePalette = ThemePalette.Default,
  val font: FontChoice = FontChoice.DMSans,
  val textSize: TextSize = TextSize.Default,
  val liquidGlass: Boolean = true,
  val labs: FastLabsState = FastLabsState.Default,
)

internal class AppearancePrefs(context: Context, scope: CoroutineScope, firstFrame: Deferred<Unit>? = null) :
  DevicePrefs<AppearanceState>(
    context, "appearance", AppearanceState(), scope, firstFrame,
    read = { saved ->
      AppearanceState(
        mode = ThemeMode.entries.firstOrNull { it.name == saved["mode"] } ?: ThemeMode.System,
        palette = ThemePalette.entries.firstOrNull { it.name == saved["palette"] } ?: ThemePalette.Default,
        font = FontChoice.entries.firstOrNull { it.name == saved["font"] } ?: FontChoice.DMSans,
        textSize = TextSize.entries.firstOrNull { it.name == saved["size"] } ?: TextSize.Default,
        liquidGlass = saved.defaultOn("liquidGlass"),
        labs = FastLabsState(saved.defaultOn("inbox"), saved.defaultOn("quickCompose")),
      ).also { if (context is FastApp) LocalDiagnostics.preferencesLoaded() }
    },
    write = {
      putString("mode", it.mode.name)
      putString("palette", it.palette.name)
      putString("font", it.font.name)
      putString("size", it.textSize.name)
      putBoolean("liquidGlass", it.liquidGlass)
      putBoolean("inbox", it.labs.inboxEnabled)
      putBoolean("quickCompose", it.labs.quickComposeEnabled)
    },
  ) {
  val personalization by lazy { PersonalizationPrefs(context, scope, firstFrame) }

  fun updateLabs(change: (FastLabsState) -> FastLabsState) = update { it.copy(labs = change(it.labs)) }
}
