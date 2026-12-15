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
import androidx.compose.foundation.text.input.rememberTextFieldState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.produceState
import androidx.compose.runtime.snapshotFlow
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.listSaver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.deepu.fast.app.theme.Fast
import dev.deepu.fast.app.theme.Glyphs
import dev.deepu.fast.app.theme.Icon
import dev.deepu.fast.app.ui.AppBar
import dev.deepu.fast.app.ui.ApprovalCardView
import dev.deepu.fast.app.ui.Composer
import dev.deepu.fast.app.ui.EmptyState
import dev.deepu.fast.app.ui.IconButton
import dev.deepu.fast.app.ui.LocalIs24Hour
import dev.deepu.fast.app.ui.PressFade
import dev.deepu.fast.app.ui.ProvideTicker
import dev.deepu.fast.app.ui.QuestionCardView
import dev.deepu.fast.app.ui.customAnswerFields
import dev.deepu.fast.core.FastClient
import dev.deepu.fast.core.ThreadRef
import dev.deepu.fast.core.ThreadSession
import dev.deepu.fast.core.model.ComposerState
import dev.deepu.fast.core.model.PendingCard
import dev.deepu.fast.core.model.ApprovalCard
import dev.deepu.fast.core.model.ApprovalDecision
import dev.deepu.fast.core.model.QuestionCard
import dev.deepu.fast.core.model.RunControl
import dev.deepu.fast.core.model.SyncState

val stringSetSaver = listSaver<MutableSetHolder, String>({ it.value.toList() }, { MutableSetHolder(it.toSet()) })

class MutableSetHolder(initial: Set<String>) {
  var value by mutableStateOf(initial)

  fun toggle(key: String) {
    value = if (key in value) value - key else value + key
  }
}

fun threadWebPath(ref: ThreadRef) = "/${ref.environmentId.value}/${ref.threadId.value}"

@Composable
fun ThreadScreen(
  client: FastClient,
  ref: ThreadRef,
  renderer: TranscriptRenderer,
  autoSend: String?,
  onAutoSendConsumed: () -> Unit,
  onBack: () -> Unit,
  onOpenWeb: (path: String, title: String) -> Unit,
) {
  val session = remember(ref) { client.openThread(ref) }
  DisposableEffect(session) { onDispose { session.close() } }
  val state by session.state.collectAsStateWithLifecycle()
  val expanded = rememberSaveable(saver = stringSetSaver) { MutableSetHolder(emptySet()) }
  val foldToggled = rememberSaveable(saver = stringSetSaver) { MutableSetHolder(emptySet()) }
  val transcript by rememberTranscriptModel(session, foldToggled)
  val handle = renderer.rememberHandle()
  val text = rememberTextFieldState()
  val webPath = threadWebPath(ref)
  val title = state.header.title
  val actions =
    remember(session) {
      TranscriptActions(
        onToggle = expanded::toggle,
        onToggleFold = foldToggled::toggle,
        onOpenWeb = { onOpenWeb(webPath, session.state.value.header.title) },
        onLoadOlder = session::loadOlder,
        onRetry = session::retry,
        onDiscard = session::discard,
      )
    }
  LaunchedEffect(autoSend) {
    if (autoSend != null) {
      handle.followNextAppend()
      session.send(autoSend)
      onAutoSendConsumed()
    }
  }
  val theme = Fast.theme
  val context = LocalContext.current
  val is24Hour = remember(context) { android.text.format.DateFormat.is24HourFormat(context) }
  ProvideTicker(if (state.composer.run is RunControl.Idle) theme.motion.relativeTimeTickMs else theme.motion.timerTickMs) {
    CompositionLocalProvider(LocalIs24Hour provides is24Hour) {
      Column(Modifier.fillMaxSize().background(theme.colors.header)) {
        AppBar(
          title = title,
          subtitle =
            when (state.sync) {
              SyncState.Connecting -> "Reconnecting…"
              SyncState.CatchingUp -> "Syncing messages…"
              SyncState.Failed -> "Could not sync messages"
              else -> state.header.subtitle
            },
          subtitleAccent = state.sync == SyncState.CatchingUp,
          onBack = onBack,
        ) {
          IconButton(Glyphs.Folder, onClick = { onOpenWeb("$webPath?panel=files", "Files") })
          IconButton(Glyphs.GitMerge, onClick = { onOpenWeb("$webPath?panel=git", "Git") })
          IconButton(Glyphs.Terminal, onClick = { onOpenWeb("$webPath?panel=terminal", "Terminal") })
        }
        Box(Modifier.weight(1f).fillMaxWidth().background(theme.colors.screen)) {
          if (transcript.count == 0 && state.sync != SyncState.Cached && state.sync != SyncState.Live) {
            EmptyState("Loading messages", "Reading this conversation from the environment.", Modifier.align(Alignment.Center))
          } else if (transcript.count == 0) {
            EmptyState(
              "No conversation yet",
              "Ask the agent to inspect the repo, run a command, or continue the active thread.",
              Modifier.align(Alignment.Center),
            )
          }
          renderer.Render(transcript, state.history, expanded.value, actions, handle, Modifier.fillMaxSize())
          ScrollToEndButton(handle, Modifier.align(Alignment.BottomCenter))
        }
        BottomPanels(state.pending, state.composer, session, text, handle, actions.onOpenWeb)
      }
    }
  }
}

@Composable
private fun rememberTranscriptModel(session: ThreadSession, foldToggled: MutableSetHolder): State<TranscriptModel> {
  val initial = remember(session) { TranscriptModel.build(session.state.value.rows, foldToggled.value) }
  return produceState(initial, session) {
    combine(session.state.map { it.rows }.distinctUntilChanged { old, new -> old === new }, snapshotFlow { foldToggled.value }, TranscriptModel::build)
      .flowOn(Dispatchers.Default)
      .collect { value = it }
  }
}

@Composable
private fun ScrollToEndButton(handle: TranscriptHandle, modifier: Modifier) {
  if (!handle.atEnd) {
    val theme = Fast.theme
    PressFade(
      onClick = handle::scrollToEnd,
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
private fun BottomPanels(
  pending: List<PendingCard>,
  composer: ComposerState,
  session: ThreadSession,
  text: TextFieldState,
  handle: TranscriptHandle,
  onOpenWeb: () -> Unit,
) {
  val theme = Fast.theme
  val question = pending.firstOrNull { it is QuestionCard } as QuestionCard?
  val approval = pending.firstOrNull { it is ApprovalCard } as ApprovalCard?
  val maxPanel = (LocalConfiguration.current.screenHeightDp * theme.size.panelMaxHeightFraction).dp
  Column(
    Modifier
      .fillMaxWidth()
      .background(theme.colors.composerPanel)
      .windowInsetsPadding(WindowInsets.ime.union(WindowInsets.navigationBars))
  ) {
    if (approval != null || question != null) {
      Column(
        Modifier
          .heightIn(max = maxPanel)
          .padding(horizontal = theme.space.gutter)
          .padding(top = theme.space.panelGap)
          .then(if (question == null) Modifier.verticalScroll(rememberScrollState()) else Modifier),
        verticalArrangement = Arrangement.spacedBy(theme.space.panelGap),
      ) {
        if (approval != null) {
          ApprovalCardView(approval, onDecision = { decision -> session.respond(approval.requestId, decision) }, onOpenWeb = onOpenWeb)
        }
        if (question != null) {
          val custom = remember(question.requestId) { customAnswerFields(question) }
          QuestionCardView(
            question,
            custom,
            onSubmit = { answers -> session.answer(question.requestId, answers) },
            onDismiss = { session.dismissQuestion(question.requestId) },
            onOpenWeb = onOpenWeb,
          )
        }
      }
    }
    if (question == null) {
      val placeholder = if (approval?.supportsFeedback == true) "Send feedback to decline this request" else "Ask anything"
      Composer(
        text = text,
        composer = composer,
        placeholder = placeholder,
        onSend = {
          val message = text.text.toString()
          if (approval != null && approval.supportsFeedback) {
            session.respond(approval.requestId, ApprovalDecision.Decline, message.trim())
          } else {
            handle.followNextAppend()
            session.send(message)
          }
          text.clearText()
        },
        onStop = session::stop,
      )
    }
  }
}
