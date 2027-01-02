package dev.deepu.fast.app.settings

import android.content.res.AssetManager
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.NonRestartableComposable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import dev.deepu.fast.app.theme.Fast
import dev.deepu.fast.app.ui.MutableSetHolder
import dev.deepu.fast.app.ui.stringSetSaver
import dev.deepu.fast.app.ui.Txt
import dev.deepu.fast.app.ui.tap
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

@Immutable
class License(val name: String, val version: String, val licenses: String, val urls: String, val text: String?, val notice: String?)

object Licenses {
  @Volatile private var loaded: List<License>? = null

  fun cached(): List<License>? = loaded

  fun from(assets: AssetManager): List<License> = loaded ?: parse(assets.open(ASSET).use { it.readBytes().decodeToString() }).also { loaded = it }

  fun parse(raw: String): List<License> {
    val texts = HashMap<String, String>(16)
    val length = raw.length
    var start = 0
    while (start < length) {
      val end = raw.indexOf(RS, start).let { if (it < 0) length else it }
      if (end - start > 2 && raw[start] == 'T' && raw[start + 1] == US) {
        val f1End = raw.indexOf(US, start + 2)
        if (f1End in (start + 2) until end) texts[raw.substring(start + 2, f1End)] = raw.substring(f1End + 1, end)
      }
      start = end + 1
    }
    val licenses = ArrayList<License>(64)
    start = 0
    while (start < length) {
      val end = raw.indexOf(RS, start).let { if (it < 0) length else it }
      if (end - start > 2 && raw[start] == 'L' && raw[start + 1] == US) {
        val f1Start = start + 2
        val f1End = raw.indexOf(US, f1Start)
        val f2End = raw.indexOf(US, f1End + 1)
        val f3End = raw.indexOf(US, f2End + 1)
        val f4End = raw.indexOf(US, f3End + 1)
        val f5End = raw.indexOf(US, f4End + 1)
        val notice = if (f5End + 1 < end) raw.substring(f5End + 1, end) else null
        licenses.add(
          License(
            raw.substring(f1Start, f1End),
            raw.substring(f1End + 1, f2End),
            raw.substring(f2End + 1, f3End),
            raw.substring(f3End + 1, f4End),
            texts[raw.substring(f4End + 1, f5End)],
            notice,
          )
        )
      }
      start = end + 1
    }
    return licenses
  }

  private const val ASSET = "licenses.txt"
  private const val RS = '\u001E'
  private const val US = '\u001F'
}

@Composable
fun LicensesScreen(onBack: () -> Unit) {
  val assets = LocalContext.current.assets
  val loaded by produceState(Licenses.cached(), assets) {
    if (value == null) value = withContext(Dispatchers.IO) { Licenses.from(assets) }
  }
  val all = loaded.orEmpty()
  val open = rememberSaveable(saver = stringSetSaver) { MutableSetHolder(emptySet()) }
  SettingsPage("Open source licenses", loaded?.let { "${it.size} entries" }, onBack) {
    items(all.size, key = { all[it].name }, contentType = { "license" }) { index ->
      val license = all[index]
      LicenseRow(license, license.name in open.value) { open.toggle(license.name) }
    }
  }
}

@Composable
@NonRestartableComposable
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
