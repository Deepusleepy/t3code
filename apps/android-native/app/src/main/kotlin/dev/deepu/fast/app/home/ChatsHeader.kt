package dev.deepu.fast.app.home

import androidx.compose.foundation.clickable
import androidx.compose.foundation.indication
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.ui.semantics.Role
import dev.deepu.fast.app.design.FastDesign
import dev.deepu.fast.app.design.FastPressFeedback
import androidx.compose.foundation.layout.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import dev.deepu.fast.app.glass.GlassBlurBand
import dev.deepu.fast.app.glass.GlassStyle
import dev.deepu.fast.app.search.*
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
  groups: () -> Unit,
  modifier: Modifier = Modifier,
  progress: State<Float> = searchProgress(search.open) { search.query = "" },
  filters: @Composable () -> Unit = {},
) {
  val colors = Fast.colors
  val revealing by remember(progress) { derivedStateOf { progress.value > 0f } }
  val searching = !inbox && (search.open || revealing)
  val manager = LocalFocusManager.current
  Column(modifier.padding(top = appBarTop()).padding(horizontal = if (inbox) 20.dp else 16.dp)) {
    Box(Modifier.fillMaxWidth().heightIn(min = 60.dp), contentAlignment = Alignment.CenterEnd) {
      if (searching) {
        GlassSearchBar(search.query, { search.results.requestScrollToItem(0); search.query = it.take(200) },
          "Search chats", search.open, progress, search::close, shown = shown, paddedAnchor = true,
          submit = { search.rememberQuery(); manager.clearFocus() }) {
          IconButton(Glyphs.Filters, "Filter chats", { search.filters = true }, iconSize = 20.dp)
        }
      } else {
        Row(Modifier.fillMaxWidth(), Arrangement.spacedBy(8.dp), Alignment.CenterVertically) {
          Column(Modifier.weight(1f)) {
            Txt(if (inbox) "Inbox" else "Chats", FastDesign.rootTitle, colors.foreground, maxLines = 1)
            if (subtitle != null) Txt(subtitle, Fast.type.label, colors.foregroundMuted, maxLines = 1)
          }
          if (!inbox) {
            GlassBlurBand(GlassStyle.Control) { band ->
              Row(band, Arrangement.spacedBy(4.dp), Alignment.CenterVertically) {
                Control(Glyphs.Groups, "Groups and actions", groups)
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
  val source = remember { MutableInteractionSource() }
  Box(Modifier.size(48.dp).clickable(source, null, role = Role.Button, onClick = click)
    .semantics { contentDescription = label }, contentAlignment = Alignment.Center) {
    Box(Modifier.size(44.dp).floatingControl().indication(source, FastPressFeedback.Circle), contentAlignment = Alignment.Center) {
      Icon(glyph, Fast.colors.foreground, if (glyph == Glyphs.Groups) 16.dp else 22.dp)
    }
  }
}
