package dev.deepu.fast.app.thread

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.ime
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.union
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.foundation.text.input.clearText
import androidx.compose.foundation.text.input.setTextAndPlaceCursorAtEnd
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.IntState
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.listSaver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.deepu.fast.app.nav.Route
import dev.deepu.fast.app.nav.WarmHandles
import dev.deepu.fast.app.theme.Fast
import dev.deepu.fast.app.theme.Glyphs
import dev.deepu.fast.app.theme.Icon
import dev.deepu.fast.app.ui.AppBar
import dev.deepu.fast.app.ui.ApprovalCardView
import dev.deepu.fast.app.ui.Composer
import dev.deepu.fast.app.ui.EmptyState
import dev.deepu.fast.app.ui.IconButton
import dev.deepu.fast.app.ui.LocalIs24Hour
import dev.deepu.fast.app.ui.OperationLine
import dev.deepu.fast.app.ui.PressFade
import dev.deepu.fast.app.ui.ProvideTicker
import dev.deepu.fast.app.ui.QuestionCardView
import dev.deepu.fast.app.ui.WaitingCardView
import dev.deepu.fast.app.ui.Words
import dev.deepu.fast.app.ui.customAnswerFields
import dev.deepu.fast.core.present.ApprovalCard
import dev.deepu.fast.core.present.QuestionCard
import dev.deepu.fast.core.present.RequestCard
import dev.deepu.fast.core.present.SendOffer
import dev.deepu.fast.core.present.ThreadModel
import dev.deepu.fast.core.present.ThreadStatus
import dev.deepu.fast.core.present.WaitingCard
import dev.deepu.fast.core.runtime.T3Core
import dev.deepu.fast.core.runtime.ThreadAction
import dev.deepu.fast.core.runtime.ThreadHandle
import kotlinx.coroutines.flow.first

val stringSetSaver = listSaver<MutableSetHolder, String>({ it.value.toList() }, { MutableSetHolder(it.toSet()) })

class MutableSetHolder(initial: Set<String>) {
  var value by mutableStateOf(initial)

  fun toggle(key: String) {
    value = if (key in value) value - key else value + key
  }
}

@Composable
fun ThreadScreen(
  core: T3Core,
  warm: WarmHandles,
  route: Route.Thread,
  fronts: IntState,
  autoSend: String?,
  onAutoSendConsumed: () -> Unit,
  onBack: () -> Unit,
  onOpenUnsupported: (title: String) -> Unit,
) {
  val open = remember(route.id) { OpenThread(warm.take(route.ref) ?: core.thread(route.ref)) }
  val handle = open.handle
  val model by handle.model.collectAsStateWithLifecycle()
  val expanded = rememberSaveable(saver = stringSetSaver) { MutableSetHolder(emptySet()) }
  val foldToggled = rememberSaveable(saver = stringSetSaver) { MutableSetHolder(emptySet()) }
  val transcript = rememberTranscriptHandle()
  val field = remember(route.id) { TextFieldState() }
  LaunchedEffect(handle) { snapshotFlow { foldToggled.value }.collect(handle::folds) }
  LaunchedEffect(handle) { snapshotFlow { field.text.toString() }.collect(handle::edit) }
  LaunchedEffect(handle) { handle.unclaimed.collect { handle.claim(field.text.toString())?.let(field::setTextAndPlaceCursorAtEnd) } }
  DisposableEffect(handle) { onDispose { handle.edit(field.text.toString()) } }
  LaunchedEffect(handle, autoSend) {
    if (autoSend == null) return@LaunchedEffect
    val ready = handle.model.first { it.composer.offer != SendOffer.Unavailable }
    transcript.followNextAppend()
    handle.send(autoSend, ready.composer)
    onAutoSendConsumed()
  }
  val actions =
    remember(handle) {
      TranscriptActions(
        onToggle = expanded::toggle,
        onToggleFold = foldToggled::toggle,
        onLoadOlder = handle::loadOlder,
        onRetry = handle::retry,
        onDiscard = handle::discard,
        onViewport = handle::viewport,
      )
    }
  val theme = Fast.theme
  val context = LocalContext.current
  val is24Hour = remember(context) { android.text.format.DateFormat.is24HourFormat(context) }
  ProvideTicker(if (model.stop == null) theme.motion.relativeTimeTickMs else theme.motion.timerTickMs) {
    CompositionLocalProvider(LocalIs24Hour provides is24Hour) {
      Box(Modifier.fillMaxSize()) {
        Column(Modifier.fillMaxSize().background(theme.colors.header)) {
          AppBar(
            title = model.header.title,
            subtitle = Words.status(model.status) ?: listOfNotNull(model.header.project, model.header.model).joinToString(" · ").ifEmpty { null },
            subtitleAccent = model.status == ThreadStatus.Syncing || model.status == ThreadStatus.Recovering,
            onBack = onBack,
          ) {
            IconButton(Glyphs.Folder, "Files", onClick = { onOpenUnsupported("Files") })
            IconButton(Glyphs.GitMerge, "Git", onClick = { onOpenUnsupported("Git") })
            IconButton(Glyphs.Terminal, "Terminal", onClick = { onOpenUnsupported("Terminal") })
          }
          Box(Modifier.weight(1f).fillMaxWidth().background(theme.colors.screen)) {
            if (model.rows.isEmpty()) ThreadEmpty(model.status, Modifier.align(Alignment.Center))
            Transcript(model.rows, model.older, expanded.value, foldToggled.value, actions, transcript, Modifier.fillMaxSize())
            ScrollToEndButton(transcript, Modifier.align(Alignment.BottomCenter))
          }
          BottomPanels(model, handle, field, transcript)
        }
        PresentedMark(handle, model, fronts)
      }
    }
  }
}

@Composable
private fun ThreadEmpty(status: ThreadStatus, modifier: Modifier) {
  when (status) {
    ThreadStatus.Opening, ThreadStatus.Syncing, ThreadStatus.Retrying, ThreadStatus.Recovering ->
      EmptyState("Loading messages", "Reading this conversation from the environment.", modifier)
    ThreadStatus.Current, ThreadStatus.Paused, ThreadStatus.Offline ->
      EmptyState("No conversation yet", "Ask the agent to inspect the repo, run a command, or continue the active thread.", modifier)
    ThreadStatus.Deleted, ThreadStatus.Forbidden, ThreadStatus.Failed, ThreadStatus.Unpaired ->
      EmptyState(Words.status(status).orEmpty(), "Go back to the thread list.", modifier)
  }
}

@Composable
private fun ScrollToEndButton(handle: TranscriptHandle, modifier: Modifier) {
  if (!handle.atEnd) {
    val theme = Fast.theme
    PressFade(
      onClick = handle::scrollToEnd,
      label = "Scroll to latest",
      modifier =
        modifier
          .padding(bottom = theme.space.panelGap)
          .size(theme.size.scrollButton)
          .background(theme.colors.floatingFill, CircleShape)
          .border(theme.size.hairline, theme.colors.border, CircleShape),
    ) {
      Icon(Glyphs.ChevronDown, theme.colors.icon, theme.size.icon)
    }
  }
}

@Composable
private fun BottomPanels(model: ThreadModel, handle: ThreadHandle, field: TextFieldState, transcript: TranscriptHandle) {
  val theme = Fast.theme
  val card: RequestCard? = model.requests.firstOrNull()
  val maxPanel = (LocalConfiguration.current.screenHeightDp * theme.size.panelMaxHeightFraction).dp
  Column(
    Modifier
      .fillMaxWidth()
      .background(theme.colors.composerPanel)
      .windowInsetsPadding(WindowInsets.ime.union(WindowInsets.navigationBars))
  ) {
    if (card != null || model.operations.isNotEmpty()) {
      Column(
        Modifier
          .heightIn(max = maxPanel)
          .padding(horizontal = theme.space.gutter)
          .padding(top = theme.space.panelGap)
          .then(if (card !is QuestionCard) Modifier.verticalScroll(rememberScrollState()) else Modifier),
        verticalArrangement = Arrangement.spacedBy(theme.space.panelGap),
      ) {
        for (operation in model.operations) key(operation.id) { OperationLine(operation, handle::retry, handle::discard) }
        if (card != null) key(card.key) { RequestCardView(card, handle) }
      }
    }
    if (card !is QuestionCard) {
      Composer(
        text = field,
        composer = model.composer,
        stop = model.stop,
        onSend = {
          transcript.followNextAppend()
          handle.send(field.text.toString(), model.composer)?.let { field.clearText() }
        },
        onStop = { stop ->
          val pending = stop.operation
          if (pending != null && pending.canRetry) handle.retry(pending.id) else handle.act(ThreadAction.Stop(stop))
        },
      )
    }
  }
}

@Composable
private fun RequestCardView(card: RequestCard, handle: ThreadHandle) {
  when (card) {
    is ApprovalCard ->
      ApprovalCardView(
        card,
        onRespond = { choice, feedback -> handle.act(ThreadAction.Respond(choice, feedback)) },
        onRetry = handle::retry,
        onDiscard = handle::discard,
      )
    is QuestionCard -> {
      val custom = remember(card.key) { customAnswerFields(card) }
      QuestionCardView(
        card,
        custom,
        onSubmit = { answers -> handle.act(ThreadAction.Answer(card, answers)) },
        onDismiss = { handle.act(ThreadAction.Dismiss(card)) },
        onRetry = handle::retry,
        onDiscard = handle::discard,
      )
    }
    is WaitingCard -> WaitingCardView(card, onRetry = handle::retry, onDiscard = handle::discard)
  }
}
