package dev.deepu.fast.app.home

import androidx.activity.compose.BackHandler
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.deepu.fast.app.glass.GlassBlurBand
import dev.deepu.fast.app.glass.GlassStyle
import dev.deepu.fast.app.search.HomeSearch
import dev.deepu.fast.app.theme.Fast
import dev.deepu.fast.app.theme.Glyph
import dev.deepu.fast.app.theme.Glyphs
import dev.deepu.fast.app.theme.Icon
import dev.deepu.fast.app.ui.*

@Composable
internal fun ChatsHeader(
  inbox: Boolean,
  subtitle: String?,
  search: HomeSearch,
  shown: Boolean,
  prefs: HomePrefs,
  archive: () -> Unit,
  pair: () -> Unit,
  commands: () -> Unit,
  modifier: Modifier,
  filters: @Composable () -> Unit,
) {
  val colors = Fast.colors
  val searching = !inbox && search.open
  Column(modifier.statusBarsPadding().padding(horizontal = 16.dp)) {
    Box(Modifier.fillMaxWidth().heightIn(min = 60.dp), contentAlignment = Alignment.CenterEnd) {
      if (searching) {
        ChatSearch(search, shown)
      } else {
        Row(Modifier.fillMaxWidth(), Arrangement.spacedBy(8.dp), Alignment.CenterVertically) {
          Column(Modifier.weight(1f)) {
            Txt(if (inbox) "Inbox" else "Chats", Fast.type.titleBold.copy(fontSize = 24.sp, lineHeight = 26.4.sp, fontWeight = FontWeight(650)), colors.foreground, maxLines = 1)
            if (subtitle != null) Txt(subtitle, Fast.type.label, colors.foregroundMuted, maxLines = 1)
          }
          if (!inbox) {
            GlassBlurBand(GlassStyle.Control) { band ->
              Row(band, Arrangement.spacedBy(8.dp), Alignment.CenterVertically) {
                var menu by remember(shown) { mutableStateOf(false) }
                Box {
                  Control(Glyphs.Groups, "Groups and actions") { menu = true }
                  FastMenu(menu, { menu = false }) {
                    FastMenuItem("Group by project", prefs.options.foldersMode, prefs.loaded) { prefs.folders(!prefs.options.foldersMode); menu = false }
                    FastMenuItem("Archived threads") { menu = false; archive() }
                    FastMenuItem("Pair a host") { menu = false; pair() }
                    FastMenuItem("Command palette") { menu = false; commands() }
                  }
                }
                Control(Glyphs.Link, "Pair a host", pair)
                Control(Glyphs.Filters, "Filter chats") { search.filters = true }
                Control(Glyphs.Search, "Search chats") { search.open = true }
              }
            }
          }
        }
      }
    }
    if (!inbox) filters()
  }
}

@Composable
private fun Control(glyph: Glyph, label: String, click: () -> Unit) {
  Pressable(click, Modifier.size(48.dp), label = label) {
    Box(Modifier.size(44.dp).floatingControl(), contentAlignment = Alignment.Center) {
      Icon(glyph, Fast.colors.foreground, if (glyph == Glyphs.Groups) 16.dp else 21.dp)
    }
  }
}

@Composable
private fun ChatSearch(search: HomeSearch, shown: Boolean) {
  val focus = remember { FocusRequester() }
  val manager = LocalFocusManager.current
  var expanded by remember { mutableStateOf(false) }
  val width by animateFloatAsState(if (expanded) 1f else 0.55f, tween(160), label = "Search width")
  LaunchedEffect(Unit) {
    expanded = true
    if (shown) focus.requestFocus()
  }
  BackHandler(shown) { search.close() }
  Row(Modifier.widthIn(min = 200.dp).fillMaxWidth(width), Arrangement.spacedBy(8.dp), Alignment.CenterVertically) {
    Row(Modifier.weight(1f).heightIn(min = 48.dp).floatingControl(stretch = true).padding(start = 14.dp), verticalAlignment = Alignment.CenterVertically) {
      BasicTextField(
        value = search.query,
        onValueChange = { search.results.requestScrollToItem(0); search.query = it.take(200) },
        singleLine = true,
        textStyle = Fast.type.body.copy(color = Fast.colors.foreground),
        cursorBrush = SolidColor(Fast.colors.primaryText),
        keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
        keyboardActions = KeyboardActions(onSearch = { search.rememberQuery(); manager.clearFocus() }),
        modifier = Modifier.weight(1f).focusRequester(focus).semantics { contentDescription = "Search chats" },
        decorationBox = { inner ->
          Box {
            if (search.query.isEmpty()) Txt("Search chats", Fast.type.body, Fast.colors.foregroundMuted, maxLines = 1)
            inner()
          }
        },
      )
      if (search.query.isNotEmpty()) IconButton(Glyphs.Close, "Clear search", {
        search.query = ""
        search.results.requestScrollToItem(0)
        focus.requestFocus()
      }, Modifier.size(48.dp))
    }
    Control(Glyphs.Filters, "Filter chats") { search.filters = true }
    Pressable(search::close, Modifier.sizeIn(minWidth = 48.dp, minHeight = 48.dp), label = "Close search") {
      Txt("Cancel", Fast.type.bodyMedium, Fast.colors.foreground)
    }
  }
}
