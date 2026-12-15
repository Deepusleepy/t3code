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
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.input.TextFieldLineLimits
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.snapshotFlow
import androidx.compose.foundation.text.input.clearText
import dev.deepu.fast.core.feed.QuestionAnswers
import dev.deepu.fast.core.feed.QuestionDraft
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.filter
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.SolidColor
import dev.deepu.fast.app.theme.Fast
import dev.deepu.fast.app.theme.Glyphs
import dev.deepu.fast.app.theme.Icon
import dev.deepu.fast.core.model.Answer
import dev.deepu.fast.core.model.ApprovalCard
import dev.deepu.fast.core.model.ApprovalDecision
import dev.deepu.fast.core.model.Question
import dev.deepu.fast.core.model.QuestionCard

@Composable
private fun CardFrame(modifier: Modifier = Modifier, content: @Composable ColumnScope.() -> Unit) {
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
    content()
  }
}

fun ApprovalDecision.tone(): ButtonTone =
  when (this) {
    ApprovalDecision.Accept -> ButtonTone.Primary
    ApprovalDecision.AcceptForSession, ApprovalDecision.AcceptAlways -> ButtonTone.Secondary
    ApprovalDecision.Decline, ApprovalDecision.Cancel -> ButtonTone.Danger
  }

@Composable
fun ApprovalCardView(card: ApprovalCard, onDecision: (ApprovalDecision, feedback: String?) -> Unit, onOpenWeb: () -> Unit) {
  val theme = Fast.theme
  val colors = theme.colors
  val type = theme.type
  CardFrame {
    Txt(
      "APPROVAL NEEDED",
      type.eyebrow,
      colors.foregroundMuted,
      maxLines = 1,
    )
    Txt(card.title, type.headlineBold, colors.foreground)
    Box(Modifier.heightIn(max = theme.size.approvalDetailMaxHeight).verticalScroll(rememberScrollState())) {
      Txt(card.detail, type.footnoteMono, colors.foregroundMuted)
    }
    val reason = card.reason
    if (reason != null) Txt(reason, type.label, colors.warningForeground)
    if (!card.answerable) {
      OpenOnHost(onOpenWeb)
      return@CardFrame
    }
    Column(verticalArrangement = Arrangement.spacedBy(theme.space.unit * 2)) {
      for (option in card.options) {
        FastButton(
          option.label,
          option.decision.tone(),
          onClick = { onDecision(option.decision, null) },
          modifier = Modifier.fillMaxWidth(),
          enabled = !card.inFlight,
        )
        val warning = option.warning
        if (warning != null) Txt(warning, type.label, colors.warningForeground)
      }
      if (card.supportsFeedback) DeclineWithFeedback(card, onDecline = { feedback -> onDecision(ApprovalDecision.Decline, feedback) })
    }
  }
}

@Composable
private fun DeclineWithFeedback(card: ApprovalCard, onDecline: (String) -> Unit) {
  val theme = Fast.theme
  var open by rememberSaveable(card.requestId.value) { mutableStateOf(false) }
  val feedback = rememberSaveable(card.requestId.value, saver = TextFieldState.Saver) { TextFieldState() }
  if (!open) {
    FastButton("Decline with feedback", ButtonTone.Secondary, onClick = { open = true }, modifier = Modifier.fillMaxWidth(), enabled = !card.inFlight)
    return
  }
  CardTextField(feedback, "Tell the agent what to do instead")
  Row(horizontalArrangement = Arrangement.spacedBy(theme.space.unit * 2)) {
    FastButton(
      "Cancel",
      ButtonTone.Secondary,
      onClick = {
        open = false
        feedback.clearText()
      },
      modifier = Modifier.weight(1f),
    )
    FastButton(
      "Send feedback",
      ButtonTone.Danger,
      onClick = { onDecline(feedback.text.toString().trim()) },
      modifier = Modifier.weight(1f),
      enabled = feedback.text.isNotBlank() && !card.inFlight,
    )
  }
}

@Composable
private fun OpenOnHost(onOpenWeb: () -> Unit) {
  Txt("This request can't be answered here.", Fast.type.footnote, Fast.colors.foregroundMuted)
  FastButton("Open on host", ButtonTone.Secondary, onClick = onOpenWeb, modifier = Modifier.fillMaxWidth())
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
    textStyle = remember(type, colors) { type.body.copy(color = colors.foreground) },
    cursorBrush = SolidColor(colors.primary),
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
  customAnswers: Map<String, TextFieldState>,
  onSubmit: (Map<String, Answer>) -> Unit,
  onDismiss: () -> Unit,
  onOpenWeb: () -> Unit,
) {
  val theme = Fast.theme
  val colors = theme.colors
  val type = theme.type
  val selections = remember(card.requestId) { mutableStateMapOf<String, List<String>>() }
  for (question in card.questions) {
    val custom = customAnswers[question.id] ?: continue
    LaunchedEffect(card.requestId, question.id) {
      snapshotFlow { custom.text.toString() }.drop(1).filter { it.isNotEmpty() }.collect { text ->
        selections[question.id] = QuestionAnswers.setCustom(question, draftOf(question, selections, customAnswers), text).selected
      }
    }
  }
  CardFrame {
    Column(
      Modifier.weight(1f, fill = false).verticalScroll(rememberScrollState()),
      verticalArrangement = Arrangement.spacedBy(theme.space.cardPad),
    ) {
      for (question in card.questions) {
        val custom = customAnswers[question.id]
        QuestionBlock(
          question,
          draft = draftOf(question, selections, customAnswers),
          custom = custom,
          enabled = card.answerable,
          onSelect = { value ->
            val next = QuestionAnswers.toggle(question, draftOf(question, selections, customAnswers), value)
            selections[question.id] = next.selected
            if (next.custom?.isEmpty() == true) custom?.clearText()
          },
        )
      }
    }
    if (!card.answerable) {
      OpenOnHost(onOpenWeb)
      return@CardFrame
    }
    val answers = QuestionAnswers.build(card.questions, card.questions.associate { it.id to draftOf(it, selections, customAnswers) })
    FastButton(
      "Submit answers",
      if (answers != null) ButtonTone.Primary else ButtonTone.Secondary,
      onClick = { if (answers != null) onSubmit(answers) },
      modifier = Modifier.fillMaxWidth(),
      enabled = answers != null && !card.inFlight,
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

fun customAnswerFields(card: QuestionCard): Map<String, TextFieldState> =
  card.questions.filter { it.allowCustomAnswer }.associate { it.id to TextFieldState(it.initialAnswer.orEmpty()) }

private fun draftOf(question: Question, selections: Map<String, List<String>>, custom: Map<String, TextFieldState>): QuestionDraft =
  QuestionDraft(selected = selections[question.id].orEmpty(), custom = custom[question.id]?.text?.toString())

@Composable
private fun QuestionBlock(question: Question, draft: QuestionDraft, custom: TextFieldState?, enabled: Boolean, onSelect: (String) -> Unit) {
  val theme = Fast.theme
  val colors = theme.colors
  val type = theme.type
  Column(verticalArrangement = Arrangement.spacedBy(theme.space.unit * 2)) {
    val header = question.header
    if (header != null) Txt(header, type.footnoteMedium, colors.foregroundMuted)
    Txt(question.prompt, type.body, colors.foreground)
    if (question.multiSelect) {
      Txt(
        if (question.minSelections > 1) "Select at least ${question.minSelections}" else "Select all that apply",
        type.label,
        colors.foregroundMuted,
      )
    }
    val shape = theme.radius.optionGroupShape
    Column(Modifier.fillMaxWidth().background(colors.groupedCard, shape)) {
      question.options.forEachIndexed { index, option ->
        if (index > 0) Box(Modifier.fillMaxWidth().height(theme.size.hairline).background(colors.borderSubtle))
        val value = QuestionAnswers.optionValue(question, index)
        val isSelected = QuestionAnswers.isSelected(question, draft, value)
        Row(
          Modifier
            .fillMaxWidth()
            .heightIn(min = theme.size.optionMinHeight)
            .tap(enabled) { onSelect(value) }
            .padding(horizontal = theme.space.cardPad, vertical = theme.space.unit * 3),
          verticalAlignment = Alignment.CenterVertically,
          horizontalArrangement = Arrangement.spacedBy(theme.space.unit * 3),
        ) {
          Column(Modifier.weight(1f)) {
            Txt(option.label, type.body, colors.foreground)
            val description = option.description
            if (description != null) Txt(description, type.footnote, colors.foregroundMuted)
          }
          Box(Modifier.size(theme.size.workIconSlot), contentAlignment = Alignment.Center) {
            if (isSelected) Icon(Glyphs.Check, colors.primaryText, theme.size.iconSmall)
          }
        }
      }
    }
    if (question.allowCustomAnswer && custom != null && enabled) CardTextField(custom, "Other answer")
  }
}
