package dev.deepu.fast.app.settings

import android.content.Context
import dev.deepu.fast.app.FastApp
import dev.deepu.fast.app.diagnostics.LocalDiagnostics
import dev.deepu.fast.app.theme.FontChoice
import dev.deepu.fast.app.theme.ThemeMode
import dev.deepu.fast.app.theme.ThemePalette
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow

enum class TextSize(val sp: Int) { Compact(14), Default(16), Large(18) }

data class AppearanceState(
  val mode: ThemeMode = ThemeMode.System,
  val palette: ThemePalette = ThemePalette.Default,
  val font: FontChoice = FontChoice.DMSans,
  val textSize: TextSize = TextSize.Default,
  val liquidGlass: Boolean = true,
  val inbox: Boolean = true,
  val quickCompose: Boolean = true,
)

internal class AppearancePrefs(context: Context) {
  private val app = context.applicationContext

  init {
    if (app is FastApp) LocalDiagnostics.install(app)
  }

  private val storage = app.getSharedPreferences("appearance", Context.MODE_PRIVATE)
  private val current = MutableStateFlow(storage.all.let { saved ->
    AppearanceState(
      mode = ThemeMode.entries.firstOrNull { it.name == saved["mode"] } ?: ThemeMode.System,
      palette = ThemePalette.entries.firstOrNull { it.name == saved["palette"] } ?: ThemePalette.Default,
      font = FontChoice.entries.firstOrNull { it.name == saved["font"] } ?: FontChoice.DMSans,
      textSize = TextSize.entries.firstOrNull { it.name == saved["size"] } ?: TextSize.Default,
      liquidGlass = saved["liquidGlass"] != false,
      inbox = saved["inbox"] != false,
      quickCompose = saved["quickCompose"] != false,
    )
  })
  val state = current.asStateFlow()

  init {
    if (app is FastApp) LocalDiagnostics.preferencesLoaded()
  }

  fun set(appearance: AppearanceState) {
    storage.edit()
      .putString("mode", appearance.mode.name)
      .putString("palette", appearance.palette.name)
      .putString("font", appearance.font.name)
      .putString("size", appearance.textSize.name)
      .putBoolean("liquidGlass", appearance.liquidGlass)
      .putBoolean("inbox", appearance.inbox)
      .putBoolean("quickCompose", appearance.quickCompose)
      .apply()
    current.value = appearance
  }
}
