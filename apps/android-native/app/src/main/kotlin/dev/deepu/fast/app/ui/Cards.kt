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
import androidx.compose.runtime.remember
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
  val shape = RoundedCornerShape(theme.radius.card)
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
fun ApprovalCardView(card: ApprovalCard, onDecision: (ApprovalDecision) -> Unit) {
  val theme = Fast.theme
  val colors = theme.colors
  val type = theme.type
  CardFrame {
    Txt(
      "APPROVAL NEEDED",
      type.caption.copy(fontWeight = type.bold, letterSpacing = type.eyebrowTracking),
      colors.foregroundMuted,
      maxLines = 1,
    )
    Txt(card.title, type.headline.copy(fontWeight = type.bold), colors.foreground)
    Box(Modifier.heightIn(max = theme.size.approvalDetailMaxHeight).verticalScroll(rememberScrollState())) {
      Txt(card.detail, type.footnote.copy(fontFamily = type.mono), colors.foregroundMuted)
    }
    val reason = card.reason
    if (reason != null) Txt(reason, type.label, colors.warningForeground)
    Column(verticalArrangement = Arrangement.spacedBy(theme.space.unit * 2)) {
      for (option in card.options) {
        FastButton(
          option.label,
          option.decision.tone(),
          onClick = { onDecision(option.decision) },
          modifier = Modifier.fillMaxWidth(),
          enabled = !card.inFlight,
        )
      }
    }
  }
}

@Composable
fun QuestionCardView(
  card: QuestionCard,
  customAnswers: Map<String, TextFieldState>,
  onSubmit: (Map<String, Answer>) -> Unit,
  onDismiss: () -> Unit,
) {
  val theme = Fast.theme
  val colors = theme.colors
  val type = theme.type
  val selections = remember(card.requestId) { mutableStateMapOf<String, Set<String>>() }
  CardFrame {
    Column(
      Modifier.weight(1f, fill = false).verticalScroll(rememberScrollState()),
      verticalArrangement = Arrangement.spacedBy(theme.space.cardPad),
    ) {
      for (question in card.questions) {
        QuestionBlock(
          question,
          selected = selections[question.id].orEmpty(),
          custom = customAnswers[question.id],
          onSelect = { value ->
            val current = selections[question.id].orEmpty()
            selections[question.id] =
              when {
                !question.multiSelect -> setOf(value)
                value in current -> current - value
                else -> current + value
              }
          },
        )
      }
    }
    val answers = collectAnswers(card.questions, selections, customAnswers)
    val complete = card.questions.all { q -> !q.required || answers.containsKey(q.id) }
    FastButton(
      "Submit answers",
      if (complete) ButtonTone.Primary else ButtonTone.Secondary,
      onClick = { onSubmit(answers) },
      modifier = Modifier.fillMaxWidth(),
      enabled = complete && !card.inFlight,
    )
    if (card.dismissible) {
      Txt(
        "Dismiss without answering",
        type.footnote.copy(fontWeight = type.medium),
        colors.primaryText,
        Modifier.align(Alignment.CenterHorizontally).padding(vertical = theme.space.unit * 2).tap(onClick = onDismiss),
      )
    }
  }
}

private fun collectAnswers(
  questions: List<Question>,
  selections: Map<String, Set<String>>,
  custom: Map<String, TextFieldState>,
): Map<String, Answer> {
  val result = LinkedHashMap<String, Answer>()
  for (q in questions) {
    val typed = custom[q.id]?.text?.toString()?.trim().orEmpty()
    val picked = selections[q.id].orEmpty()
    when {
      q.multiSelect && (picked.isNotEmpty() || typed.isNotEmpty()) ->
        result[q.id] = Answer.Multi(picked.toList() + listOfNotNull(typed.ifEmpty { null }))
      typed.isNotEmpty() -> result[q.id] = Answer.Single(typed)
      picked.isNotEmpty() -> result[q.id] = Answer.Single(picked.first())
    }
  }
  return result
}

@Composable
private fun QuestionBlock(question: Question, selected: Set<String>, custom: TextFieldState?, onSelect: (String) -> Unit) {
  val theme = Fast.theme
  val colors = theme.colors
  val type = theme.type
  Column(verticalArrangement = Arrangement.spacedBy(theme.space.unit * 2)) {
    val header = question.header
    if (header != null) Txt(header, type.footnote.copy(fontWeight = type.medium), colors.foregroundMuted)
    Txt(question.prompt, type.body, colors.foreground)
    if (question.multiSelect) Txt("Select all that apply", type.label, colors.foregroundMuted)
    val shape = RoundedCornerShape(theme.radius.optionGroup)
    Column(Modifier.fillMaxWidth().background(colors.groupedCard, shape)) {
      question.options.forEachIndexed { index, option ->
        if (index > 0) Box(Modifier.fillMaxWidth().height(theme.size.hairline).background(colors.borderSubtle))
        val value = option.value ?: option.label
        val isSelected = value in selected
        Row(
          Modifier
            .fillMaxWidth()
            .heightIn(min = theme.size.optionMinHeight)
            .tap { onSelect(value) }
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
    if (question.allowCustomAnswer && custom != null) {
      val shape = RoundedCornerShape(theme.radius.small * 2)
      BasicTextField(
        state = custom,
        modifier =
          Modifier
            .fillMaxWidth()
            .background(colors.card, shape)
            .border(theme.size.hairline, colors.border, shape)
            .padding(horizontal = theme.space.cardPad, vertical = theme.space.unit * 3),
        textStyle = type.body.copy(color = colors.foreground),
        cursorBrush = SolidColor(colors.primary),
        lineLimits = TextFieldLineLimits.MultiLine(1, 3),
        decorator = { field ->
          Box {
            if (custom.text.isEmpty()) Txt("Other answer", type.body, colors.placeholder, maxLines = 1)
            field()
          }
        },
      )
    }
  }
}
