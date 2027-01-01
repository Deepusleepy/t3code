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
    is ApprovalCard -> if (card.pushHooks != null) Words.PUSH_HOOKS_QUESTION else Words.requestType(card.type)
    is QuestionCard -> if (card.prompts.all { it.requirement == Requirement.Optional }) "Optional question" else "Question"
    is WaitingCard -> "Waiting for details"
  }
  Column(Modifier.weight(1f, fill = false).fillMaxWidth().glassSurface(GlassStyle.Panel, 24.dp).clip(PanelShape(24.dp)).padding(horizontal = 10.dp)) {
    Row(verticalAlignment = Alignment.CenterVertically) {
      Txt(title, Fast.type.footnoteMedium, Fast.colors.foreground, Modifier.weight(1f).padding(start = 4.dp), maxLines = 1)
      if (requests.size > 1) {
        val at = requests.indexOf(card)
        IconButton(Glyphs.ChevronLeft, "Previous request", { requests.getOrNull(at - 1)?.let(onSelect) }, enabled = at > 0, iconSize = 16.dp)
        Txt("${at + 1} of ${requests.size}", Fast.type.caption, Fast.colors.foregroundMuted)
        IconButton(Glyphs.ChevronRight, "Next request", { requests.getOrNull(at + 1)?.let(onSelect) }, enabled = at < requests.lastIndex, iconSize = 16.dp)
      }
      IconButton(if (collapsed) Glyphs.ChevronUp else Glyphs.ChevronDown,
        if (collapsed) "Expand request" else "Collapse request", { collapsed = !collapsed }, iconSize = 18.dp)
    }
    if (!collapsed) key(card.key) {
      states.SaveableStateProvider(card.key) {
        if (owner != null) Txt(owner, Fast.type.caption, Fast.colors.foregroundMuted)
        when (card) {
          is ApprovalCard -> ApprovalBody(card, status, composer.redirects.any { it.key == card.key },
            { choice, feedback -> handle.act(ThreadAction.Respond(choice, feedback)) }, handle::retry, handle::discard)
          is QuestionCard -> Questions(card, status, handle)
          is WaitingCard -> WaitingCardView(card, null, handle::retry, handle::discard)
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
  val scopes = card.choices.filter { it.kind == ChoiceKind.AllowForSession || it.kind == ChoiceKind.AllowAlways }
  val inlineFeedback = card.takesFeedback && decline != null && !redirects
  val feedback = rememberSaveable(redirects, saver = TextFieldState.Saver) { TextFieldState() }
  var writing by rememberSaveable(redirects) { mutableStateOf(false) }
  Column(Modifier.weight(1f, false).fillMaxWidth().verticalScroll(rememberScrollState()).padding(horizontal = 6.dp, vertical = 4.dp),
    verticalArrangement = Arrangement.spacedBy(6.dp)) {
    card.appName?.let { Txt(it, Fast.type.caption, colors.foregroundMuted) }
    card.title?.takeUnless { it == Words.requestType(card.type) }?.let { Txt(it, Fast.type.bodyMedium, colors.foreground) }
    card.pushHooks?.let { hooks ->
      for ((label, code) in Words.pushHookRows(hooks)) {
        Txt(label, Fast.type.caption, colors.foregroundMuted)
        Txt(code, Fast.type.footnoteMono, colors.foreground)
      }
    }
    card.prompt?.takeUnless { it == card.title }?.let { Txt(it, Fast.type.footnoteMono, colors.foreground) }
    card.reason?.let { Txt(it, Fast.type.footnote, colors.foregroundMuted) }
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
  Row(Modifier.fillMaxWidth().padding(vertical = 6.dp), Arrangement.spacedBy(6.dp), Alignment.CenterVertically) {
    for (choice in card.choices.sortedBy { it.kind == ChoiceKind.AllowOnce }) {
      if (choice in scopes) continue
      val allow = choice.kind == ChoiceKind.AllowOnce
      val withFeedback = inlineFeedback && writing && choice == decline
      FastButton(if (allow) "Allow once" else choice.label ?: Words.choice(choice.kind),
        if (allow) ButtonTone.Primary else ButtonTone.Secondary,
        { respond(choice, if (withFeedback) feedback.text.toString().trim() else null) },
        Modifier.weight(1f), enabled = !withFeedback || feedback.text.isNotBlank())
    }
    if (scopes.isNotEmpty()) Box {
      IconButton(Glyphs.ChevronDown, "More approval scopes", { expanded = true })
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
private fun ColumnScope.Questions(card: QuestionCard, status: ThreadStatus, handle: ThreadHandle) {
  val selections = rememberSelections(card.key)
  val custom = rememberCustomAnswers(card.key) {
    card.prompts.filter { it.allowsCustom }.associate { it.id to TextFieldState((it.initial as? AnswerValue.Single)?.value.orEmpty()) }
  }
  val customOpen = rememberSelections(card.key)
  var step by rememberSaveable { mutableIntStateOf(0) }
  val prompt = card.prompts.getOrNull(step) ?: return
  val id = prompt.id
  fun other(p: QuestionPrompt) = customOpen[p.id]?.isNotEmpty() ?: (p.initial is AnswerValue.Single || p.choices.isEmpty())
  fun draft(p: QuestionPrompt) = if (other(p)) QuestionDraft(custom = custom[p.id]?.text?.toString())
    else QuestionDraft(selected = selections[p.id].orEmpty())
  val current = draft(prompt)
  val colors = Fast.colors
  key(id) {
    Column(Modifier.weight(1f, false).verticalScroll(rememberScrollState()).padding(horizontal = 4.dp),
      verticalArrangement = Arrangement.spacedBy(4.dp)) {
      if (card.prompts.size > 1) {
        val optional = if (prompt.requirement == Requirement.Optional) " · Optional" else ""
        Txt("Question ${step + 1} of ${card.prompts.size}$optional", Fast.type.caption, colors.foregroundMuted)
      }
      prompt.header?.let { Txt(it, Fast.type.footnoteMedium, colors.foregroundMuted) }
      Txt(prompt.prompt, Fast.type.body, colors.foreground)
      if (prompt.multiple) {
        val limit = prompt.maxSelections
        Txt(when {
          limit == prompt.minSelections -> "Select $limit"
          limit != null -> "Select ${prompt.minSelections} to $limit"
          prompt.minSelections > 0 -> "Select at least ${prompt.minSelections}"
          else -> "Select all that apply"
        }, Fast.type.caption, colors.foregroundMuted)
      }
      for (choice in prompt.choices) {
        val checked = QuestionAnswers.isSelected(prompt, current, choice.value)
        val enabled = card.answerable && (checked || !prompt.multiple || current.selected.size < (prompt.maxSelections ?: Int.MAX_VALUE))
        AnswerOption(choice.label, choice.description, prompt.multiple, checked, enabled) {
          customOpen[id] = emptyList()
          selections[id] = QuestionAnswers.toggle(prompt, current, choice.value).selected
        }
      }
      val field = custom[id]
      if (field != null && !(prompt.multiple && prompt.requirement == Requirement.Required && prompt.minSelections > 0)) {
        if (prompt.choices.isNotEmpty()) AnswerOption("Other answer", null, prompt.multiple, other(prompt), card.answerable) {
          customOpen[id] = if (other(prompt)) emptyList() else listOf(id)
        }
        if (other(prompt) && card.answerable) AnswerField(field, "Type your answer")
      }
      card.operation?.let { OperationStatus(it, handle::retry, handle::discard) }
      if (!card.answerable && card.operation == null) Txt(Words.notAnswerable(status), Fast.type.footnote, colors.foregroundMuted)
    }
  }
  if (!card.answerable) return
  Row(Modifier.fillMaxWidth().padding(vertical = 6.dp), Arrangement.spacedBy(6.dp), Alignment.CenterVertically) {
    if (step > 0) FastButton("Back", ButtonTone.Secondary, { step-- }, Modifier.weight(1f))
    else if (card.dismissible) FastButton("Dismiss", ButtonTone.Secondary, { handle.act(ThreadAction.Dismiss(card)) }, Modifier.weight(1f))
    if (step < card.prompts.lastIndex) {
      FastButton("Next", ButtonTone.Primary, { step++ }, Modifier.weight(1f),
        enabled = prompt.requirement == Requirement.Optional || QuestionAnswers.resolve(prompt, current) != null)
    } else {
      val answers = QuestionAnswers.build(card.prompts, card.prompts.associate { it.id to draft(it) })
      FastButton("Submit answers", ButtonTone.Primary, { if (answers != null) handle.act(ThreadAction.Answer(card, answers)) },
        Modifier.weight(1f), enabled = answers != null)
    }
  }
}

@Composable
internal fun AnswerOption(label: String, description: String?, multiple: Boolean, checked: Boolean, enabled: Boolean, select: () -> Unit) {
  val colors = Fast.colors
  val indicator = if (multiple) RoundedCornerShape(5.dp) else CircleShape
  Row(Modifier.fillMaxWidth().clip(Fast.radius.fieldShape)
    .then(if (checked) Modifier.background(colors.selectedRow) else Modifier)
    .selectable(checked, interactionSource = null, indication = FastPress, enabled = enabled,
      role = if (multiple) Role.Checkbox else Role.RadioButton, onClick = select)
    .heightIn(min = Fast.size.touch).padding(8.dp), Arrangement.spacedBy(10.dp), Alignment.CenterVertically) {
    Box(Modifier.size(18.dp).border(1.dp, colors.iconMuted, indicator), contentAlignment = Alignment.Center) {
      if (checked && multiple) Icon(Glyphs.Check, colors.foreground, 14.dp)
      else if (checked) Spacer(Modifier.size(10.dp).background(colors.foreground, CircleShape))
    }
    Column {
      Txt(label, Fast.type.footnoteMedium, colors.foreground)
      description?.let { Txt(it, Fast.type.caption, colors.foregroundMuted) }
    }
  }
}

@Composable
private fun AnswerField(field: TextFieldState, label: String) {
  BasicTextField(state = field, textStyle = Fast.theme.composerTextStyle, cursorBrush = Fast.theme.cursorBrush,
    modifier = Modifier.fillMaxWidth().background(Fast.colors.subtle, Fast.radius.fieldShape).padding(12.dp)
      .semantics { contentDescription = label })
}
