package dev.deepu.fast.app.thread

import dev.deepu.fast.app.glass.GlassStyle
import dev.deepu.fast.app.glass.PanelShape
import dev.deepu.fast.app.glass.glassSurface
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.SaveableStateHolder
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.deepu.fast.app.design.FastPressFeedback
import dev.deepu.fast.app.design.fastClickable
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import dev.deepu.fast.app.theme.Fast
import dev.deepu.fast.app.theme.Glyphs
import dev.deepu.fast.app.theme.Icon
import dev.deepu.fast.app.ui.*
import dev.deepu.fast.core.outbox.AnswerValue
import dev.deepu.fast.core.present.*
import dev.deepu.fast.core.runtime.ThreadAction
import dev.deepu.fast.core.runtime.ThreadHandle

@Composable
internal fun ColumnScope.PinnedRequest(
  requests: List<RequestCard>,
  card: RequestCard,
  states: SaveableStateHolder,
  owner: String?,
  status: ThreadStatus,
  handle: ThreadHandle,
  composer: ComposerModel,
  onSelect: (RequestCard) -> Unit,
) {
  var collapsed by rememberSaveable { mutableStateOf(false) }
  val title = when (card) {
    is ApprovalCard -> when {
      card.pushHooks != null -> Words.PUSH_HOOKS_QUESTION
      card.type == RequestType.Command -> "Run this command?"
      else -> Words.requestType(card.type)
    }
    is QuestionCard -> if (card.prompts.all { it.requirement == Requirement.Optional }) "Optional question" else "Question"
    is WaitingCard -> "Waiting for details"
  }
  Column(Modifier.weight(1f, false).fillMaxWidth().glassSurface(GlassStyle.Panel, 24.dp)
    .clip(PanelShape(24.dp)).padding(horizontal = 8.dp)) {
    val at = requests.indexOfFirst { it.request == card.request }
    key(card.key) {
      states.SaveableStateProvider(card.key) {
        val step = rememberSaveable { mutableIntStateOf(0) }
        val heading = if (card is QuestionCard && card.prompts.size > 1) {
          val optional = card.prompts.getOrNull(step.intValue)?.requirement == Requirement.Optional
          val label = if (optional) "Optional question" else "Question"
          if (requests.size > 1) label else "$label ${step.intValue + 1} of ${card.prompts.size}"
        } else title
        RequestHeader(heading, at, requests.size, collapsed, { collapsed = !collapsed },
          { index -> requests.getOrNull(index)?.let(onSelect) }, card is ApprovalCard && card.type == RequestType.Command)
        val body = rememberSaveableStateHolder()
        if (!collapsed) body.SaveableStateProvider("answer") {
          if (owner != null) Txt(owner, Fast.type.caption, Fast.colors.foregroundMuted)
          when (card) {
            is ApprovalCard -> ApprovalBody(card, status, composer.redirects.any { it.key == card.key },
              { choice, feedback -> handle.act(ThreadAction.Respond(choice, feedback)) }, handle::retry, handle::discard)
            is QuestionCard -> Questions(card, status, handle, step)
            is WaitingCard -> WaitingCardView(card, null, handle::retry, handle::discard)
          }
        }
      }
    }
  }
}

@Composable
internal fun ColumnScope.ApprovalBody(
  card: ApprovalCard,
  status: ThreadStatus,
  redirects: Boolean,
  respond: (ApprovalChoice, String?) -> Unit,
  retry: (OperationModel) -> Unit,
  discard: (OperationModel) -> Unit,
) {
  val colors = Fast.colors
  val decline = card.choices.firstOrNull { it.kind == ChoiceKind.Decline }
  val scopes = remember(card) { card.choices.filter { it.kind == ChoiceKind.AllowForSession || it.kind == ChoiceKind.AllowAlways } }
  val inlineFeedback = card.takesFeedback && decline != null && !redirects
  val feedback = rememberSaveable(redirects, saver = TextFieldState.Saver) { TextFieldState() }
  var writing by rememberSaveable(redirects) { mutableStateOf(false) }
  Column(Modifier.weight(1f, false).fillMaxWidth().verticalScroll(rememberScrollState()).padding(horizontal = 10.dp, vertical = 2.dp),
    verticalArrangement = Arrangement.spacedBy(6.dp)) {
    card.appName?.let { Txt(it, Fast.type.caption, colors.foregroundMuted) }
    card.title?.takeUnless { it == Words.requestType(card.type) }?.let { Txt(it, Fast.type.bodyMedium, colors.foreground) }
    card.pushHooks?.let { hooks ->
      for ((label, code) in Words.pushHookRows(hooks)) {
        Txt(label, Fast.type.caption, colors.foregroundMuted)
        ApprovalEvidence(code, false)
      }
    }
    card.reason?.takeUnless { it == card.title || it == card.prompt }?.let { Txt(it, Fast.type.body, colors.glassMuted) }
    card.prompt?.takeUnless { it == card.title }?.let { ApprovalEvidence(it, card.type == RequestType.FileChange) }
    card.fullAccessOverride?.let { Txt(Words.fullAccessOverride(it), Fast.type.label, colors.warningForeground) }
    for (choice in card.choices) choice.warning?.let {
      Txt("${choice.label ?: Words.choice(choice.kind)} · $it", Fast.type.label, colors.warningForeground)
    }
    card.operation?.let { OperationStatus(it, retry, discard) }
    if (!card.answerable && card.operation == null) Txt(Words.notAnswerable(status), Fast.type.footnote, colors.foregroundMuted)
    if (card.answerable && inlineFeedback) {
      Pressable({ writing = !writing }, Modifier.heightIn(min = Fast.size.touch)) {
        Txt("Decline with feedback", Fast.type.footnoteMedium, colors.primaryText)
      }
      if (writing) AnswerField(feedback, "Feedback")
    }
  }
  if (!card.answerable) return
  var expanded by remember { mutableStateOf(false) }
  val allow = card.choices.firstOrNull { it.kind == ChoiceKind.AllowOnce }
  RequestActions {
    for (choice in card.choices) {
      if (choice in scopes || choice == allow) continue
      val withFeedback = inlineFeedback && writing && choice == decline
      RequestButton(choice.label ?: Words.choice(choice.kind), false, !withFeedback || remember(feedback) { derivedStateOf { feedback.text.isNotBlank() } }.value) {
        respond(choice, if (withFeedback) feedback.text.toString().trim() else null)
      }
    }
    Spacer(Modifier.weight(1f))
    ApprovalConfirm(allow != null, scopes.isNotEmpty(), { if (allow != null) respond(allow, null) }, { expanded = true }) {
      FastMenu(expanded, { expanded = false }) {
        for (choice in scopes) FastMenuItem(choice.label ?: Words.choice(choice.kind)) {
          expanded = false
          respond(choice, null)
        }
      }
    }
  }
}

@Composable
private fun ColumnScope.Questions(card: QuestionCard, status: ThreadStatus, handle: ThreadHandle, stepState: MutableIntState) {
  val selections = rememberSelections(card.key)
  val custom = rememberCustomAnswers(card.key) {
    card.prompts.filter { it.allowsCustom }.associate { it.id to TextFieldState((it.initial as? AnswerValue.Single)?.value.orEmpty()) }
  }
  val customOpen = rememberSelections(card.key)
  var step by stepState
  val prompt = card.prompts.getOrNull(step) ?: return
  val id = prompt.id
  fun other(p: QuestionPrompt) = customOpen[p.id]?.isNotEmpty() ?: (p.initial is AnswerValue.Single || p.choices.isEmpty())
  fun draft(p: QuestionPrompt) = if (other(p)) QuestionDraft(custom = custom[p.id]?.text?.toString())
    else QuestionDraft(selected = selections[p.id].orEmpty())
  val current = if (other(prompt)) QuestionDraft() else QuestionDraft(selected = selections[id].orEmpty())
  val colors = Fast.colors
  key(id) {
    Column(Modifier.weight(1f, false).verticalScroll(rememberScrollState()).padding(horizontal = 10.dp)) {
      prompt.header?.let { Txt(it, Fast.type.footnoteMedium, colors.foregroundMuted) }
      Txt(prompt.prompt, Fast.type.bodyMedium.copy(fontSize = 18.sp), colors.foreground, Modifier.padding(bottom = 6.dp))
      if (prompt.multiple) {
        val limit = prompt.maxSelections
        Txt(when {
          limit == prompt.minSelections -> "Select $limit"
          limit != null -> "Select ${prompt.minSelections} to $limit"
          prompt.minSelections > 0 -> "Select at least ${prompt.minSelections}"
          else -> "Select all that apply"
        }, Fast.type.caption, colors.foregroundMuted)
      }
      for ((index, choice) in prompt.choices.withIndex()) {
        if (index > 0) RequestDivider()
        val checked = QuestionAnswers.isSelected(prompt, current, choice.value)
        val enabled = card.answerable && (checked || !prompt.multiple || current.selected.size < (prompt.maxSelections ?: Int.MAX_VALUE))
        AnswerOption(choice.label, choice.description, prompt.multiple, checked, enabled) {
          customOpen[id] = emptyList()
          selections[id] = QuestionAnswers.toggle(prompt, current, choice.value).selected
        }
      }
      val field = custom[id]
      if (field != null && !(prompt.multiple && prompt.requirement == Requirement.Required && prompt.minSelections > 0)) {
        if (prompt.choices.isNotEmpty()) RequestDivider()
        if (prompt.choices.isNotEmpty()) AnswerOption("Other answer", if (other(prompt)) null else "Write your own answer", prompt.multiple, other(prompt), card.answerable) {
          customOpen[id] = if (other(prompt)) emptyList() else listOf(id)
        }
        if (other(prompt) && card.answerable) AnswerField(field, "Type your answer")
      }
      card.operation?.let { OperationStatus(it, handle::retry, handle::discard) }
      if (!card.answerable && card.operation == null) Txt(Words.notAnswerable(status), Fast.type.footnote, colors.foregroundMuted)
    }
  }
  if (!card.answerable) return
  RequestActions {
    if (step > 0) RequestButton("Back", false) { step-- }
    else if (card.dismissible) RequestButton("Dismiss", false) { handle.act(ThreadAction.Dismiss(card)) }
    Spacer(Modifier.weight(1f))
    if (step < card.prompts.lastIndex) {
      QuestionOverflow(card.prompts.map { it.prompt }, step) { step = it }
      RequestButton("Next", true, prompt.requirement == Requirement.Optional || remember(prompt, custom, selections, customOpen) {
        derivedStateOf { QuestionAnswers.resolve(prompt, draft(prompt)) != null }
      }.value) { step++ }
    } else {
      fun answers() = QuestionAnswers.build(card.prompts, card.prompts.associate { it.id to draft(it) })
      val enabled by remember(card.prompts, custom, selections, customOpen) {
        derivedStateOf {
          answers() != null && (card.prompts.any { it.requirement != Requirement.Optional } ||
            card.prompts.any { draft(it).let { d -> d.selected.isNotEmpty() || !d.custom.isNullOrBlank() } })
        }
      }
      RequestButton(if (card.prompts.size == 1) "Send answer" else "Submit answers", true, enabled) {
        answers()?.let { handle.act(ThreadAction.Answer(card, it)) }
      }
    }
  }
}

@Composable
internal fun QuestionOverflow(prompts: List<String>, step: Int, select: (Int) -> Unit) {
  var open by remember { mutableStateOf(false) }
  Box {
    IconButton(Glyphs.Dots, "Go to question", { open = true }, Modifier.size(44.dp), tint = Fast.colors.glassMuted)
    FastMenu(open, { open = false }) {
      prompts.forEachIndexed { index, text ->
        FastMenuItem("${index + 1}. $text", selected = index == step) {
          open = false
          select(index)
        }
      }
    }
  }
}

@Composable
@NonRestartableComposable
internal fun AnswerOption(label: String, description: String?, multiple: Boolean, checked: Boolean, enabled: Boolean, select: () -> Unit) {
  val colors = Fast.colors
  val indicator = if (multiple) RoundedCornerShape(5.dp) else CircleShape
  Row(Modifier.fillMaxWidth().clip(Fast.radius.fieldShape)
    .then(if (checked) Modifier.background(colors.choice) else Modifier)
    .selectable(checked, interactionSource = null, indication = FastPressFeedback.Row, enabled = enabled,
      role = if (multiple) Role.Checkbox else Role.RadioButton, onClick = select)
    .heightIn(min = if (description == null) 48.dp else 64.dp).padding(8.dp), Arrangement.spacedBy(10.dp), Alignment.CenterVertically) {
    Box(Modifier.size(21.dp).border(1.4.dp, if (colors.isDark && !checked) colors.foreground.copy(alpha = .34f) else colors.iconMuted, indicator), contentAlignment = Alignment.Center) {
      if (checked && multiple) Icon(Glyphs.Check, colors.foreground, 14.dp)
      else if (checked) Spacer(Modifier.size(10.dp).background(colors.foreground, CircleShape))
    }
    Column {
      Txt(label, Fast.type.body, colors.foreground)
      description?.let { Txt(it, Fast.type.meta.copy(fontSize = 14.sp), colors.glassMuted) }
    }
  }
}

@Composable
private fun AnswerField(field: TextFieldState, label: String) {
  BasicTextField(state = field, textStyle = Fast.theme.composerTextStyle, cursorBrush = Fast.theme.cursorBrush,
    modifier = Modifier.fillMaxWidth().background(Fast.colors.subtle, Fast.radius.fieldShape).padding(12.dp)
      .semantics { contentDescription = label })
}

@Composable
@NonRestartableComposable
internal fun RequestHeader(title: String, at: Int, count: Int, collapsed: Boolean, collapse: () -> Unit, select: (Int) -> Unit, strong: Boolean) {
  val colors = Fast.colors
  Row(Modifier.fillMaxWidth().heightIn(min = 54.dp), verticalAlignment = Alignment.CenterVertically) {
    Txt(title, if (strong) Fast.type.bodyMedium else Fast.type.meta.copy(fontSize = 14.sp), if (strong) colors.foreground else colors.glassMuted,
      Modifier.weight(1f).padding(start = 10.dp), maxLines = 2)
    if (count > 1) {
      IconButton(Glyphs.ChevronLeft, "Previous request", { select(at - 1) }, Modifier.size(44.dp), enabled = at > 0, iconSize = 20.dp)
      Txt("${at + 1} of $count", Fast.type.caption, colors.foreground)
      IconButton(Glyphs.ChevronRight, "Next request", { select(at + 1) }, Modifier.size(44.dp), enabled = at < count - 1, iconSize = 20.dp)
    }
    IconButton(if (collapsed) Glyphs.ChevronUp else Glyphs.ChevronDown,
      if (collapsed) "Expand request" else "Collapse request", collapse, Modifier.size(44.dp), tint = colors.foregroundMuted, iconSize = 21.dp)
  }
}

@Composable
@NonRestartableComposable
internal fun RequestDivider() {
  Spacer(Modifier.fillMaxWidth().height(Fast.size.hairline).background(Fast.colors.separator))
}

@Composable
@NonRestartableComposable
internal fun RequestActions(content: @Composable RowScope.() -> Unit) {
  val compact = androidx.compose.ui.platform.LocalConfiguration.current.screenHeightDp < 420
  Row(Modifier.fillMaxWidth().padding(start = 4.dp, end = 10.dp, top = if (compact) 2.dp else 12.dp, bottom = if (compact) 2.dp else 14.dp),
    verticalAlignment = Alignment.CenterVertically, content = content)
}

@Composable
@NonRestartableComposable
internal fun RequestButton(label: String, primary: Boolean, enabled: Boolean = true, click: () -> Unit) {
  val colors = Fast.colors
  val fill = if (enabled) colors.foreground else colors.foreground.copy(alpha = if (colors.isDark) .10f else .065f)
  val ink = if (!enabled) colors.foregroundMuted else if (primary) colors.screen else colors.foreground
  Box(Modifier.heightIn(min = 44.dp).clip(CircleShape)
    .then(if (primary) Modifier.background(fill).widthIn(min = 78.dp) else Modifier)
    .fastClickable(if (primary) FastPressFeedback.Strong else FastPressFeedback.Row, enabled, click)
    .padding(horizontal = 12.dp, vertical = 6.dp), contentAlignment = Alignment.Center) {
    Txt(label, (if (primary) Fast.type.bodyMedium else Fast.type.body).copy(fontSize = 16.sp), ink, maxLines = 2)
  }
}

@Composable
@NonRestartableComposable
internal fun ApprovalConfirm(once: Boolean, scopes: Boolean, approve: () -> Unit, expand: () -> Unit, menu: @Composable () -> Unit = {}) {
  val colors = Fast.colors
  Row(Modifier.clip(CircleShape).background(colors.foreground), verticalAlignment = Alignment.CenterVertically) {
    if (once) Box(Modifier.heightIn(min = 44.dp).fastClickable(FastPressFeedback.Strong, onClick = approve)
      .padding(horizontal = 18.dp, vertical = 6.dp), contentAlignment = Alignment.Center) {
      Txt("Allow once", Fast.type.bodyMedium, colors.screen)
    }
    if (scopes) {
      if (once) Spacer(Modifier.size(1.dp, 24.dp).background(colors.screen.copy(alpha = .42f)))
      Box(Modifier.size(44.dp).semantics { contentDescription = "More approval scopes" }
        .fastClickable(FastPressFeedback.Strong, onClick = expand), contentAlignment = Alignment.Center) {
        Icon(Glyphs.ChevronDown, colors.screen, 20.dp)
        menu()
      }
    }
  }
}
