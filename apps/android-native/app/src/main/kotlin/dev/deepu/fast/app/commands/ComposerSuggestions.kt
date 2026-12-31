package dev.deepu.fast.app.commands

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.structuralEqualityPolicy
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.unit.dp
import dev.deepu.fast.app.theme.Fast
import dev.deepu.fast.app.theme.Glyphs
import dev.deepu.fast.app.theme.Icon
import dev.deepu.fast.app.ui.FastPress
import dev.deepu.fast.app.ui.GroupedCard
import dev.deepu.fast.app.ui.Txt
import dev.deepu.fast.core.commands.BuiltIn
import dev.deepu.fast.core.commands.CommandCatalog
import dev.deepu.fast.core.commands.CommandSource
import dev.deepu.fast.core.commands.ComposerEdit
import dev.deepu.fast.core.commands.Kind
import dev.deepu.fast.core.commands.MentionMatcher
import dev.deepu.fast.core.commands.Suggestion
import dev.deepu.fast.core.commands.Trigger

private fun TextFieldState.trigger() = if (selection.collapsed) Trigger.at(text, selection.start) else null

@Composable
fun ComposerSuggestions(
  text: TextFieldState,
  source: CommandSource?,
  actions: Set<BuiltIn>,
  modifier: Modifier = Modifier,
  onSelect: (ComposerEdit) -> Unit,
) {
  val active by remember(text) { derivedStateOf(structuralEqualityPolicy()) { text.trigger() } }
  var cachedCatalog by remember(source) { mutableStateOf<CommandCatalog?>(null) }
  val trigger = active ?: return
  key(source) {
    val results = if (trigger.marker == '@') {
      if (source == null) return
      val entries by produceState(emptyList<Suggestion>(), source, trigger.query) {
        value = MentionMatcher.search(source, trigger.query)
      }
      entries
    } else {
      if (source != null && cachedCatalog == null) {
        LaunchedEffect(source) { cachedCatalog = source.catalog() }
      }
      val catalog = cachedCatalog ?: CommandCatalog.Empty
      remember(trigger, catalog, actions) { catalog.match(trigger, actions) }
    }
    if (results.isEmpty()) return
    val listState = rememberLazyListState()
    LaunchedEffect(trigger.marker, trigger.query) { listState.scrollToItem(0) }
    Box(modifier.fillMaxWidth().padding(horizontal = Fast.theme.space.composerBandH, vertical = 4.dp), contentAlignment = Alignment.BottomCenter) {
      GroupedCard(Modifier.widthIn(max = Fast.size.readableMaxWidth).shadow(6.dp, Fast.radius.cardShape)) {
        LazyColumn(
          Modifier.heightIn(max = 208.dp).semantics {
            liveRegion = LiveRegionMode.Polite
            stateDescription = CommandWords.results(results.size)
          },
          state = listState,
        ) {
          items(results, key = { it.key }, contentType = { it.kind }) { item ->
            SuggestionRow(item) {
              if (trigger == text.trigger() && (item.action != null || source?.current() == true)) {
                onSelect(trigger.select(text.text, item))
              }
            }
          }
        }
      }
    }
  }
}

@Composable
private fun SuggestionRow(item: Suggestion, onClick: () -> Unit) {
  val glyph = when (item.kind) {
    Kind.Command -> Glyphs.Terminal
    Kind.Skill -> Glyphs.Sparkle
    Kind.File -> Glyphs.Changes
    Kind.Folder -> Glyphs.Folder
  }
  val detail = CommandWords.detail(item)
  Row(
    Modifier.fillMaxWidth().heightIn(min = 52.dp)
      .clickable(interactionSource = null, indication = FastPress, role = Role.Button, onClickLabel = CommandWords.select(item), onClick = onClick)
      .padding(horizontal = 14.dp, vertical = 6.dp),
    verticalAlignment = Alignment.CenterVertically,
    horizontalArrangement = Arrangement.spacedBy(10.dp),
  ) {
    Icon(glyph, Fast.colors.primaryText, 18.dp)
    Column(Modifier.weight(1f)) {
      Txt(item.title, Fast.type.footnoteMedium, Fast.colors.foreground, maxLines = 1)
      if (detail.isNotEmpty()) Txt(detail, Fast.type.caption, Fast.colors.foregroundMuted, maxLines = 1)
    }
    Txt(CommandWords.badge(item.kind), Fast.type.captionMedium, Fast.colors.foregroundMuted, maxLines = 1)
  }
}

@Composable
internal fun Suggestions(text: TextFieldState, source: @Composable () -> CommandSource?, model: () -> Unit, side: (() -> Unit)? = null) {
  val triggered by remember(text) { derivedStateOf { text.trigger() != null } }
  if (!triggered) return
  val actions = if (side == null) setOf(BuiltIn.Model) else setOf(BuiltIn.Model, BuiltIn.Side, BuiltIn.Btw)
  ComposerSuggestions(text, source(), actions) { edit ->
    val ask = edit.action == BuiltIn.Side || edit.action == BuiltIn.Btw
    if (ask && side == null) return@ComposerSuggestions
    text.edit {
      replace(0, length, if (ask) edit.text.substringAfter(' ', "") else edit.text)
      selection = androidx.compose.ui.text.TextRange(if (ask) length else edit.cursor)
    }
    if (ask) side?.invoke()
    if (edit.action == BuiltIn.Model) model()
  }
}
