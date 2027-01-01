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
import androidx.compose.foundation.text.input.setTextAndPlaceCursorAtEnd
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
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
import dev.deepu.fast.core.ThreadRef
import dev.deepu.fast.core.commands.BuiltIn
import dev.deepu.fast.core.commands.CommandCatalog
import dev.deepu.fast.core.commands.CommandSource
import dev.deepu.fast.core.commands.ComposerEdit
import dev.deepu.fast.core.commands.Kind
import dev.deepu.fast.core.commands.MentionMatcher
import dev.deepu.fast.core.commands.Suggestion
import dev.deepu.fast.core.commands.Trigger
import dev.deepu.fast.core.runtime.T3Core

internal fun composerTrigger(text: CharSequence, cursor: Int): Trigger? {
  Trigger.at(text, cursor)?.let { return it }
  if (cursor !in 1..text.length) return null
  var start = cursor
  while (start > 0 && !text[start - 1].isWhitespace()) start--
  if (start == cursor || text[start] !in "#:") return null
  val marker = text[start]
  val mapped = StringBuilder(text).apply { setCharAt(start, '@') }
  return Trigger.at(mapped, cursor)?.copy(marker = marker)
}

private fun TextFieldState.trigger() = if (selection.collapsed) composerTrigger(text, selection.start) else null

internal fun Trigger.edit(text: CharSequence, item: Suggestion): ComposerEdit {
  val insertion = when (marker) {
    '#' -> "#${item.name}"
    ':' -> item.description
    else -> return select(text, item)
  }
  val suffix = if (end == text.length) " " else text.substring(end)
  val next = text.substring(0, start) + insertion + suffix
  return ComposerEdit(next, start + insertion.length + if (suffix.first().isWhitespace()) 1 else 0, null)
}

@Composable
internal fun ProjectPulls(core: T3Core, ref: ThreadRef): List<Suggestion> {
  val scope = rememberCoroutineScope()
  val store = remember(core, ref) { core.pullRequests(scope) }
  DisposableEffect(store) {
    store.open()
    onDispose { store.close() }
  }
  val state by store.state.collectAsState()
  val project = core.shell(ref.environmentId)?.value?.state?.threads?.get(ref.threadId.value)?.projectId ?: return emptyList()
  return remember(state, project) {
    state.sources.filter { it.environment == ref.environmentId && !it.stale }.flatMap { source ->
      source.page.entries.filter { it.ref.projectId == project }.map { entry ->
        Suggestion(Kind.Command, entry.ref.key.number.toString(), entry.title)
      }
    }.distinctBy { it.name }
  }
}

@Composable
fun PromptSuggestion(text: TextFieldState, suggestion: String) {
  val empty by remember(text) { derivedStateOf { text.text.isEmpty() } }
  if (empty && suggestion.isNotBlank()) {
    GroupedCard(Modifier.padding(horizontal = 12.dp)) {
      Txt(suggestion, Fast.type.footnote, Fast.colors.foregroundMuted,
        Modifier.fillMaxWidth().clickable(role = Role.Button, onClickLabel = "Use suggested prompt") {
          if (text.text.isEmpty()) text.setTextAndPlaceCursorAtEnd(suggestion)
        }.heightIn(min = Fast.size.touch).padding(12.dp), maxLines = 2)
    }
  }
}

@Composable
private fun rememberTrigger(text: TextFieldState): Trigger? {
  val active by remember(text) { derivedStateOf(structuralEqualityPolicy()) { text.trigger() } }
  return active
}

@Composable
fun ComposerSuggestions(
  text: TextFieldState,
  source: CommandSource?,
  actions: Set<BuiltIn>,
  modifier: Modifier = Modifier,
  pulls: @Composable () -> List<Suggestion> = { emptyList() },
  trigger: Trigger? = rememberTrigger(text),
  onSelect: (ComposerEdit) -> Unit,
) {
  var cachedCatalog by remember(source) { mutableStateOf<CommandCatalog?>(null) }
  if (trigger == null) return
  key(source) {
    val results = if (trigger.marker == '#') {
      val entries = pulls()
      remember(entries, trigger.query) {
        entries.filter { it.name.startsWith(trigger.query) || it.description.contains(trigger.query, true) }.take(20)
      }
    } else if (trigger.marker == '@') {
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
      remember(trigger, catalog, actions) {
        catalog.match(trigger, actions).filter { trigger.marker != ':' || it.description.isNotBlank() }
      }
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
            SuggestionRow(item, trigger.marker) {
              if (trigger == text.trigger() && (item.action != null || trigger.marker == '#' || source?.current() == true)) {
                onSelect(trigger.edit(text.text, item))
              }
            }
          }
        }
      }
    }
  }
}

@Composable
private fun SuggestionRow(item: Suggestion, marker: Char, onClick: () -> Unit) {
  val glyph = if (marker == '#') Glyphs.PullRequest else when (item.kind) {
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
      Txt(if (marker == '#') "#${item.name}" else item.title, Fast.type.footnoteMedium, Fast.colors.foreground, maxLines = 1)
      if (detail.isNotEmpty()) Txt(detail, Fast.type.caption, Fast.colors.foregroundMuted, maxLines = 1)
    }
    Txt(when (marker) {
      '#' -> "PR"
      ':' -> "Instructions"
      else -> CommandWords.badge(item.kind)
    }, Fast.type.captionMedium, Fast.colors.foregroundMuted, maxLines = 1)
  }
}

@Composable
internal fun Suggestions(
  text: TextFieldState,
  source: @Composable () -> CommandSource?,
  model: () -> Unit,
  side: (() -> Unit)? = null,
  clear: (() -> Unit)? = null,
  usage: (() -> Unit)? = null,
  pulls: @Composable () -> List<Suggestion> = { emptyList() },
  prompt: String? = null,
) {
  if (prompt != null) PromptSuggestion(text, prompt)
  val trigger = rememberTrigger(text) ?: return
  val actions = remember(side != null, clear != null, usage != null) {
    buildSet {
      add(BuiltIn.Model)
      if (side != null) addAll(listOf(BuiltIn.Side, BuiltIn.Btw))
      if (clear != null) add(BuiltIn.Clear)
      if (usage != null) add(BuiltIn.Usage)
    }
  }
  ComposerSuggestions(text, source(), actions, pulls = pulls, trigger = trigger) { edit ->
    val ask = edit.action == BuiltIn.Side || edit.action == BuiltIn.Btw
    if (ask && side == null) return@ComposerSuggestions
    text.edit {
      replace(0, length, if (ask) edit.text.substringAfter(' ', "") else edit.text)
      selection = androidx.compose.ui.text.TextRange(if (ask) length else edit.cursor)
    }
    if (ask) side?.invoke()
    when (edit.action) {
      BuiltIn.Model -> model()
      BuiltIn.Clear -> clear?.invoke()
      BuiltIn.Usage -> usage?.invoke()
      else -> Unit
    }
  }
}
