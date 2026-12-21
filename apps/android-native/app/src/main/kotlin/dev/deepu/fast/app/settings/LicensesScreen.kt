package dev.deepu.fast.app.settings

import android.content.res.AssetManager
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import dev.deepu.fast.app.theme.Fast
import dev.deepu.fast.app.thread.MutableSetHolder
import dev.deepu.fast.app.thread.stringSetSaver
import dev.deepu.fast.app.ui.Txt
import dev.deepu.fast.app.ui.tap

@Immutable
class License(val name: String, val version: String, val licenses: String, val urls: String, val text: String?, val notice: String?)

object Licenses {
  @Volatile private var loaded: List<License>? = null

  fun from(assets: AssetManager): List<License> = loaded ?: parse(assets.open(ASSET).use { it.readBytes().decodeToString() }).also { loaded = it }

  fun parse(raw: String): List<License> {
    val records = raw.split(RS).filter { it.isNotEmpty() }.map { it.split(US) }
    val texts = records.filter { it[0] == "T" }.associate { it[1] to it[2] }
    return records.filter { it[0] == "L" }.map { License(it[1], it[2], it[3], it[4], texts[it[5]], it[6].ifEmpty { null }) }
  }

  private const val ASSET = "licenses.txt"
  private const val RS = '\u001E'
  private const val US = '\u001F'
}

@Composable
fun LicensesScreen(onBack: () -> Unit) {
  val assets = LocalContext.current.assets
  val all = remember(assets) { Licenses.from(assets) }
  val open = rememberSaveable(saver = stringSetSaver) { MutableSetHolder(emptySet()) }
  SettingsPage("Open source licenses", "${all.size} entries", onBack) {
    items(all.size, key = { all[it].name }, contentType = { "license" }) { index ->
      val license = all[index]
      LicenseRow(license, license.name in open.value) { open.toggle(license.name) }
    }
  }
}

@Composable
private fun LicenseRow(license: License, open: Boolean, onToggle: () -> Unit) {
  val theme = Fast.theme
  val colors = theme.colors
  Column(
    Modifier.fillMaxWidth().tap(onClick = onToggle).padding(horizontal = theme.space.gutter, vertical = theme.space.unit * 2.5f),
    verticalArrangement = Arrangement.spacedBy(theme.space.unit),
  ) {
    Txt(if (license.version.isEmpty()) license.name else "${license.name} ${license.version}", theme.type.bodyMedium, colors.foreground, maxLines = 2)
    Txt(license.licenses.replace('\n', ' '), theme.type.footnote, colors.foregroundMuted, maxLines = 2)
    if (open) {
      if (license.urls.isNotEmpty()) Txt(license.urls, theme.type.footnoteMono, colors.foregroundMuted)
      license.notice?.let { Txt(it, theme.type.footnoteMono, colors.foreground) }
      license.text?.let { Txt(it, theme.type.footnoteMono, colors.foreground) }
    }
  }
}
