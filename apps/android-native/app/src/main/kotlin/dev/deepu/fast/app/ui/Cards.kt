package dev.deepu.fast.app.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.input.TextFieldLineLimits
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.foundation.text.input.clearText
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.NonRestartableComposable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.Saver
import androidx.compose.runtime.saveable.listSaver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.snapshots.SnapshotStateMap
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.Dp
import dev.deepu.fast.app.nav.WarmHandles
import dev.deepu.fast.app.theme.Fast
import dev.deepu.fast.app.theme.Glyphs
import dev.deepu.fast.app.theme.Icon
import dev.deepu.fast.core.ThreadRef
import dev.deepu.fast.core.outbox.AnswerValue
import dev.deepu.fast.core.present.ApprovalCard
import dev.deepu.fast.core.present.ApprovalChoice
import dev.deepu.fast.core.present.AskingChild
import dev.deepu.fast.core.present.ChildAsk
import dev.deepu.fast.core.present.ChoiceKind
import dev.deepu.fast.core.present.MessageAuthor
import dev.deepu.fast.core.present.OperationModel
import dev.deepu.fast.core.present.QuestionAnswers
import dev.deepu.fast.core.present.QuestionCard
import dev.deepu.fast.core.present.QuestionDraft
import dev.deepu.fast.core.present.QuestionPrompt
import dev.deepu.fast.core.outbox.BACKGROUND_WORK_RUNNING
import dev.deepu.fast.core.outbox.SKILL_REQUIRES_NEW_TURN
import dev.deepu.fast.core.present.QueueModel
import dev.deepu.fast.core.present.QueuedMessage
import dev.deepu.fast.core.present.ThreadStatus
import dev.deepu.fast.core.present.WaitingCard
import dev.deepu.fast.core.runtime.ChildAnswer
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.filter

@Composable
@NonRestartableComposable
private fun CardFrame(owner: String?, modifier: Modifier = Modifier, content: @Composable ColumnScope.() -> Unit) {
  val theme = Fast.theme
  val shape = theme.radius.cardShape
  Column(
    modifier
      .fillMaxWidth()
      .background(theme.colors.cardAlt, shape)
      .border(theme.size.hairline, theme.colors.border, shape)
      .padding(theme.space.cardPad),
    verticalArrangement = Arrangement.spacedBy(theme.space.cardGap),
  ) {
    if (owner != null) Txt(owner, theme.type.labelMedium, theme.colors.foregroundMuted)
    content()
  }
}

fun ChoiceKind.tone(): ButtonTone =
  when (this) {
    ChoiceKind.AllowOnce -> ButtonTone.Primary
    ChoiceKind.AllowForSession, ChoiceKind.AllowAlways -> ButtonTone.Secondary
    ChoiceKind.Decline, ChoiceKind.Cancel -> ButtonTone.Danger
  }

@Composable
fun ApprovalCardView(
  card: ApprovalCard,
  owner: String?,
  status: ThreadStatus,
  onRespond: (ApprovalChoice, feedback: String?) -> Unit,
  onRetry: (OperationModel) -> Unit,
  onDiscard: (OperationModel) -> Unit,
  boxRedirects: Boolean = false,
) {
  val theme = Fast.theme
  val colors = theme.colors
  val type = theme.type
  CardFrame(owner) {
    Txt(card.appName?.uppercase() ?: "APPROVAL NEEDED", type.eyebrow, colors.foregroundMuted, maxLines = 1)
    val hooks = card.pushHooks
    Txt(if (hooks != null) Words.PUSH_HOOKS_QUESTION else card.title ?: Words.requestType(card.type), type.headlineBold, colors.foreground)
    val prompt = card.prompt
    if (hooks != null) {
      Column(Modifier.heightIn(max = theme.size.approvalDetailMaxHeight).verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(theme.space.unit * 2)) {
        for ((label, code) in Words.pushHookRows(hooks)) {
          Column {
            Txt(label, type.label, colors.foregroundMuted)
            Txt(code, type.footnoteMono, colors.foreground)
          }
        }
      }
    } else if (prompt != null) {
      Box(Modifier.heightIn(max = theme.size.approvalDetailMaxHeight).verticalScroll(rememberScrollState())) {
        Txt(prompt, type.footnoteMono, colors.foregroundMuted)
      }
    }
    val reason = card.reason
    if (reason != null) Txt(reason, type.label, colors.warningForeground)
    val override = card.fullAccessOverride
    if (override != null) {
      var why by rememberSaveable(card.key) { mutableStateOf(false) }
      Column(Modifier.tap { why = !why }, verticalArrangement = Arrangement.spacedBy(theme.space.unit)) {
        Txt(Words.FULL_ACCESS_OVERRIDE_QUESTION, type.labelMedium, colors.primaryText)
        if (why) Txt(Words.fullAccessOverride(override), type.label, colors.foregroundMuted)
      }
    }
    val feedback = rememberDeclineFeedback(card.key)
    val operation = card.operation
    if (operation != null) OperationStatus(operation, onRetry, onDiscard)
    if (!card.answerable) {
      if (operation == null) Txt(Words.notAnswerable(status), type.footnote, colors.foregroundMuted)
      return@CardFrame
    }
    Column(verticalArrangement = Arrangement.spacedBy(theme.space.unit * 2)) {
      for (choice in card.choices) {
        FastButton(
          choice.label ?: Words.choice(choice.kind),
          choice.kind.tone(),
          onClick = { onRespond(choice, null) },
          modifier = Modifier.fillMaxWidth(),
        )
        val warning = choice.warning
        if (warning != null) Txt(warning, type.label, colors.warningForeground)
      }
      val decline = card.choices.firstOrNull { it.kind == ChoiceKind.Decline }
      if (card.takesFeedback && decline != null && !boxRedirects) DeclineWithFeedback(feedback, onDecline = { text -> onRespond(decline, text) })
    }
  }
}

@Composable
@NonRestartableComposable
fun OperationStatus(operation: OperationModel, onRetry: (OperationModel) -> Unit, onDiscard: (OperationModel) -> Unit) {
  val theme = Fast.theme
  val colors = theme.colors
  val type = theme.type
  val decision = operation.decision
  Column(verticalArrangement = Arrangement.spacedBy(theme.space.unit)) {
    if (decision != null) Txt("You chose: " + Words.decision(decision), type.footnoteMedium, colors.foreground)
    Txt(Words.phase(operation), type.label, if (operation.canRetry) colors.dangerForeground else colors.foregroundMuted)
    if (operation.canRetry || operation.canDiscard) {
      Row(horizontalArrangement = Arrangement.spacedBy(theme.space.unit * 2)) {
        if (operation.canRetry) FastButton("Try again", ButtonTone.Primary, onClick = { onRetry(operation) }, modifier = Modifier.weight(1f))
        if (operation.canDiscard) FastButton(Words.forget(operation), ButtonTone.Secondary, onClick = { onDiscard(operation) }, modifier = Modifier.weight(1f))
      }
    }
  }
}

private class DeclineFeedback(open: Boolean, val text: TextFieldState) {
  var open by mutableStateOf(open)
}

private val declineFeedbackSaver: Saver<DeclineFeedback, Any> =
  listSaver(save = { listOf(it.open, it.text.text.toString()) }, restore = { (open, text) -> DeclineFeedback(open as Boolean, TextFieldState(text as String)) })

@Composable
private fun rememberDeclineFeedback(cardKey: String): DeclineFeedback =
  rememberSaveable(cardKey, saver = declineFeedbackSaver) { DeclineFeedback(false, TextFieldState()) }

@Composable
@NonRestartableComposable
private fun DeclineWithFeedback(feedback: DeclineFeedback, onDecline: (String) -> Unit) {
  val theme = Fast.theme
  if (!feedback.open) {
    FastButton("Decline with feedback", ButtonTone.Secondary, onClick = { feedback.open = true }, modifier = Modifier.fillMaxWidth())
    return
  }
  val text = feedback.text
  CardTextField(text, "Tell the agent what to do instead")
  Row(horizontalArrangement = Arrangement.spacedBy(theme.space.unit * 2)) {
    FastButton(
      "Cancel",
      ButtonTone.Secondary,
      onClick = {
        feedback.open = false
        text.clearText()
      },
      modifier = Modifier.weight(1f),
    )
    FastButton(
      "Send feedback",
      ButtonTone.Danger,
      onClick = { onDecline(text.text.toString().trim()) },
      modifier = Modifier.weight(1f),
      enabled = text.text.isNotBlank(),
    )
  }
}

@Composable
private fun CardTextField(state: TextFieldState, placeholder: String) {
  val theme = Fast.theme
  val colors = theme.colors
  val type = theme.type
  val shape = theme.radius.fieldShape
  BasicTextField(
    state = state,
    modifier =
      Modifier
        .fillMaxWidth()
        .background(colors.card, shape)
        .border(theme.size.hairline, colors.border, shape)
        .padding(horizontal = theme.space.cardPad, vertical = theme.space.unit * 3),
    textStyle = theme.composerTextStyle,
    cursorBrush = theme.cursorBrush,
    lineLimits = TextFieldLineLimits.MultiLine(1, 3),
    decorator = { field ->
      Box {
        if (state.text.isEmpty()) Txt(placeholder, type.body, colors.placeholder, maxLines = 1)
        field()
      }
    },
  )
}

@Composable
fun QuestionCardView(
  card: QuestionCard,
  owner: String?,
  status: ThreadStatus,
  onSubmit: (Map<String, AnswerValue>) -> Unit,
  onDismiss: () -> Unit,
  onRetry: (OperationModel) -> Unit,
  onDiscard: (OperationModel) -> Unit,
  boxAnswers: Boolean = false,
) {
  val theme = Fast.theme
  val colors = theme.colors
  val type = theme.type
  val selections = rememberSelections(card.key)
  val customAnswers = rememberCustomAnswers(card.key) { customAnswerFields(card) }
  for (prompt in card.prompts) {
    val custom = customAnswers[prompt.id] ?: continue
    LaunchedEffect(card.key, prompt.id) {
      snapshotFlow { custom.text.toString() }.drop(1).filter { it.isNotEmpty() }.collect { text ->
        selections[prompt.id] = QuestionAnswers.setCustom(prompt, draftOf(prompt, selections, customAnswers), text).selected
      }
    }
  }
  CardFrame(owner) {
    Column(verticalArrangement = Arrangement.spacedBy(theme.space.cardPad)) {
      for (prompt in card.prompts) {
        val custom = customAnswers[prompt.id]
        QuestionBlock(
          prompt,
          draft = draftOf(prompt, selections, customAnswers),
          custom = custom,
          enabled = card.answerable,
          inBox = boxAnswers,
          onSelect = { value ->
            val next = QuestionAnswers.toggle(prompt, draftOf(prompt, selections, customAnswers), value)
            selections[prompt.id] = next.selected
            if (next.custom?.isEmpty() == true) custom?.clearText()
          },
        )
      }
    }
    val operation = card.operation
    if (operation != null) OperationStatus(operation, onRetry, onDiscard)
    if (!card.answerable) {
      if (operation == null) Txt(Words.notAnswerable(status), type.footnote, colors.foregroundMuted)
      return@CardFrame
    }
    val answers = QuestionAnswers.build(card.prompts, card.prompts.associate { it.id to draftOf(it, selections, customAnswers) })
    if (!boxAnswers || card.prompts.any { it.choices.isNotEmpty() }) FastButton(
      "Submit answers",
      if (answers != null) ButtonTone.Primary else ButtonTone.Secondary,
      onClick = { if (answers != null) onSubmit(answers) },
      modifier = Modifier.fillMaxWidth(),
      enabled = answers != null,
    )
    if (card.dismissible) {
      Txt(
        "Dismiss without answering",
        type.footnoteMedium,
        colors.primaryText,
        Modifier.align(Alignment.CenterHorizontally).padding(vertical = theme.space.unit * 2).tap(onClick = onDismiss),
      )
    }
  }
}

private fun customAnswerFields(card: QuestionCard): Map<String, TextFieldState> =
  card.prompts.filter { it.allowsCustom }.associate { it.id to TextFieldState((it.initial as? AnswerValue.Single)?.value.orEmpty()) }

@Composable
internal fun rememberSelections(cardKey: String): SnapshotStateMap<String, List<String>> =
  rememberSaveable(cardKey, saver = selectionsSaver) { mutableStateMapOf() }

@Composable
internal fun rememberCustomAnswers(cardKey: String, initial: () -> Map<String, TextFieldState>): Map<String, TextFieldState> =
  rememberSaveable(cardKey, saver = customAnswersSaver, init = initial)

private val selectionsSaver: Saver<SnapshotStateMap<String, List<String>>, Any> =
  listSaver(
    save = { map -> map.flatMap { (id, values) -> listOf(id, ArrayList(values)) } },
    restore = { saved ->
      mutableStateMapOf<String, List<String>>().apply { saved.chunked(2).forEach { (id, values) -> put(id as String, (values as List<*>).map { it as String }) } }
    },
  )

private val customAnswersSaver: Saver<Map<String, TextFieldState>, Any> =
  listSaver(
    save = { fields -> fields.flatMap { (id, field) -> listOf(id, field.text.toString()) } },
    restore = { saved -> saved.chunked(2).associate { (id, text) -> id as String to TextFieldState(text as String) } },
  )

private fun draftOf(prompt: QuestionPrompt, selections: Map<String, List<String>>, custom: Map<String, TextFieldState>): QuestionDraft =
  QuestionDraft(selected = selections[prompt.id].orEmpty(), custom = custom[prompt.id]?.text?.toString())

@Composable
@NonRestartableComposable
private fun QuestionBlock(prompt: QuestionPrompt, draft: QuestionDraft, custom: TextFieldState?, enabled: Boolean, inBox: Boolean, onSelect: (String) -> Unit) {
  val theme = Fast.theme
  val colors = theme.colors
  val type = theme.type
  Column(verticalArrangement = Arrangement.spacedBy(theme.space.unit * 2)) {
    val header = prompt.header
    if (header != null) Txt(header, type.footnoteMedium, colors.foregroundMuted)
    Txt(prompt.prompt, type.body, colors.foreground)
    if (prompt.multiple) {
      Txt(
        when {
          prompt.maxSelections == prompt.minSelections -> "Select ${prompt.minSelections}"
          prompt.maxSelections != null && prompt.minSelections > 0 -> "Select ${prompt.minSelections} to ${prompt.maxSelections}"
          prompt.maxSelections != null -> "Select up to ${prompt.maxSelections}"
          prompt.minSelections > 1 -> "Select at least ${prompt.minSelections}"
          else -> "Select all that apply"
        },
        type.label,
        colors.foregroundMuted,
      )
    }
    val shape = theme.radius.optionGroupShape
    Column(Modifier.fillMaxWidth().background(colors.groupedCard, shape)) {
      prompt.choices.forEachIndexed { index, choice ->
        if (index > 0) Box(Modifier.fillMaxWidth().height(theme.size.hairline).background(colors.borderSubtle))
        val isSelected = QuestionAnswers.isSelected(prompt, draft, choice.value)
        Row(
          Modifier
            .fillMaxWidth()
            .heightIn(min = theme.size.optionMinHeight)
            .tap(enabled && (isSelected || !prompt.multiple || draft.selected.size < (prompt.maxSelections ?: Int.MAX_VALUE))) { onSelect(choice.value) }
            .padding(horizontal = theme.space.cardPad, vertical = theme.space.unit * 3),
          verticalAlignment = Alignment.CenterVertically,
          horizontalArrangement = Arrangement.spacedBy(theme.space.unit * 3),
        ) {
          Column(Modifier.weight(1f)) {
            Txt(choice.label, type.body, colors.foreground)
            val description = choice.description
            if (description != null) Txt(description, type.footnote, colors.foregroundMuted)
          }
          Box(Modifier.size(theme.size.workIconSlot), contentAlignment = Alignment.Center) {
            if (isSelected) Icon(Glyphs.Check, colors.primaryText, theme.size.iconSmall)
          }
        }
      }
    }
    if (prompt.allowsCustom && custom != null && enabled && !inBox) CardTextField(custom, "Other answer")
  }
}

@Composable
@NonRestartableComposable
fun WaitingCardView(card: WaitingCard, owner: String?, onRetry: (OperationModel) -> Unit, onDiscard: (OperationModel) -> Unit) {
  CardFrame(owner) {
    Txt("Waiting for the host to send this request", Fast.type.footnote, Fast.colors.foregroundMuted)
    val operation = card.operation
    if (operation != null) OperationStatus(operation, onRetry, onDiscard)
  }
}

@Composable
@NonRestartableComposable
fun OperationLine(operation: OperationModel, onRetry: (OperationModel) -> Unit, onDiscard: (OperationModel) -> Unit) {
  if (operation.rejectionCode == SKILL_REQUIRES_NEW_TURN) {
    val theme = Fast.theme
    Column(verticalArrangement = Arrangement.spacedBy(theme.space.unit * 2)) {
      Txt(if (operation.canRestartSkill) "This skill needs a new turn. Keep it queued or stop the current turn to run it now." else "This skill needs a new turn. It will stay queued.", theme.type.footnote, theme.colors.foreground)
      Row(horizontalArrangement = Arrangement.spacedBy(theme.space.unit * 3)) {
        if (operation.canDiscard) Txt("Keep queued", theme.type.labelMedium, theme.colors.foregroundMuted, Modifier.tap { onDiscard(operation) })
        if (operation.canRestartSkill) Txt("Stop and run skill", theme.type.labelMedium, theme.colors.dangerForeground, Modifier.tap { onRetry(operation.confirmSkillRestart()) })
      }
    }
    return
  }
  val text = if (operation.rejectionCode == BACKGROUND_WORK_RUNNING) "Background work is running. Wait for it to finish before retrying." else "${Words.operation(operation)} · ${Words.phase(operation)}"
  OutcomeLine(text, 2, operation, { onRetry(operation) }, { onDiscard(operation) }, unlessDiscardable = null)
}

@Composable
@NonRestartableComposable
fun RecoveryLine(label: String, text: String, onDismiss: () -> Unit, onKeep: (() -> Unit)?) {
  val theme = Fast.theme
  Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(theme.space.unit * 3)) {
    Txt("$label · “${text.trim()}”", theme.type.label, theme.colors.foregroundMuted, Modifier.weight(1f), maxLines = 2)
    Txt("Dismiss", theme.type.labelMedium, theme.colors.foregroundMuted, Modifier.tap(onClick = onDismiss), maxLines = 1)
    if (onKeep != null) Txt("Open in the box", theme.type.labelMedium, theme.colors.primaryText, Modifier.tap(onClick = onKeep).padding(vertical = theme.space.unit * 2), maxLines = 1)
  }
}

@Composable
@NonRestartableComposable
fun ChildAnswerLine(answer: ChildAnswer, onRetry: (ChildAnswer) -> Unit, onDismiss: (ChildAnswer) -> Unit) =
  OutcomeLine(Words.childAnswer(answer), 4, answer.operation, { onRetry(answer) }, { onDismiss(answer) }, unlessDiscardable = "Dismiss")

@Composable
@NonRestartableComposable
private fun OutcomeLine(text: String, maxLines: Int, operation: OperationModel, onRetry: () -> Unit, onEnd: () -> Unit, unlessDiscardable: String?) {
  val theme = Fast.theme
  val colors = theme.colors
  val type = theme.type
  val end = if (operation.canDiscard) Words.forget(operation) else unlessDiscardable
  Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(theme.space.unit * 3)) {
    Txt(text, type.label, colors.foregroundMuted, Modifier.weight(1f), maxLines = maxLines)
    if (operation.canRetry) Txt("Retry", type.labelMedium, colors.primaryText, Modifier.tap(onClick = onRetry), maxLines = 1)
    if (end != null) Txt(end, type.labelMedium, colors.foregroundMuted, Modifier.tap(onClick = onEnd), maxLines = 1)
  }
}

@Composable
fun AskingChildren(children: List<AskingChild>, maxHeight: Dp, warm: WarmHandles, onOpen: (ThreadRef) -> Unit) {
  val theme = Fast.theme
  val colors = theme.colors
  val type = theme.type
  Column(Modifier.heightIn(max = maxHeight).verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(theme.space.unit * 2)) {
    for (child in children) {
      key(child.ref.threadId.value) {
        Row(
          Modifier.fillMaxWidth().opensThread(child.ref, warm, onOpen).heightIn(min = theme.size.workRowMinHeight),
          verticalAlignment = Alignment.CenterVertically,
          horizontalArrangement = Arrangement.spacedBy(theme.space.unit * 2),
        ) {
          if (child.ask == ChildAsk.Approval) Icon(Glyphs.Shield, colors.warningForeground, theme.size.iconSmall)
          else Icon(Glyphs.HelpCircle, colors.statusIndigo, theme.size.iconSmall)
          Txt(Words.childAsk(child), type.labelMedium, colors.foreground, Modifier.weight(1f), maxLines = 2)
          Icon(Glyphs.ChevronRight, colors.iconMuted, theme.size.iconSmall)
        }
      }
    }
  }
}
