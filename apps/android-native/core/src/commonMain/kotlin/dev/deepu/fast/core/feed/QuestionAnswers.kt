package dev.deepu.fast.core.feed

import dev.deepu.fast.core.model.Answer
import dev.deepu.fast.core.model.Question

data class QuestionDraft(
  val selected: List<String> = emptyList(),
  val custom: String? = null,
  val attachmentCount: Int = 0,
  val attachmentsBlocked: Boolean = false,
)

/** Answer rules for pending questions, matching the host's pendingUserInput handling. */
object QuestionAnswers {
  fun optionValue(question: Question, index: Int): String {
    val option = question.options[index]
    return option.value ?: option.label.trim()
  }

  fun seed(questions: List<Question>, drafts: Map<String, QuestionDraft>): Map<String, QuestionDraft> {
    val seeds = questions.filter { it.initialAnswer != null && it.allowCustomAnswer && it.id !in drafts }
    if (seeds.isEmpty()) return drafts
    return drafts + seeds.associate { it.id to QuestionDraft(custom = it.initialAnswer) }
  }

  fun isSelected(question: Question, draft: QuestionDraft?, value: String): Boolean {
    if (question.allowCustomAnswer && !draft?.custom?.trim().isNullOrEmpty()) return false
    val resolved = resolveOption(question, value) ?: return false
    return resolved in selectedValues(question, draft?.selected)
  }

  fun toggle(question: Question, draft: QuestionDraft?, value: String): QuestionDraft {
    val resolved = resolveOption(question, value) ?: return draft ?: QuestionDraft()
    if (!question.multiSelect) return QuestionDraft(selected = listOf(resolved), custom = "")
    val selected = selectedValues(question, draft?.selected)
    return QuestionDraft(selected = if (resolved in selected) selected - resolved else selected + resolved, custom = "")
  }

  fun setCustom(question: Question, draft: QuestionDraft?, custom: String): QuestionDraft {
    if (!question.allowCustomAnswer) return draft ?: QuestionDraft()
    val keep = if (question.initialAnswer != null || custom.trim().isNotEmpty()) emptyList() else selectedValues(question, draft?.selected)
    return QuestionDraft(selected = keep, custom = custom)
  }

  fun resolve(question: Question, draft: QuestionDraft?): Answer? {
    if (draft?.attachmentsBlocked == true) return null
    val selectionsRequired = question.multiSelect && question.required && question.minSelections > 0
    val custom =
      when {
        !question.allowCustomAnswer -> null
        question.initialAnswer != null -> draft?.custom
        else -> draft?.custom?.trim()?.ifEmpty { null }
      }
    if (!custom.isNullOrEmpty() && !selectionsRequired) return Answer.Single(custom)
    if (question.optional && question.options.isEmpty()) return Answer.Single("")
    val selected = selectedValues(question, draft?.selected)
    val fallback = custom ?: if (question.allowCustomAnswer && (draft?.attachmentCount ?: 0) > 0) "" else null
    if (question.multiSelect) {
      if (selected.isEmpty()) {
        if (selectionsRequired) return null
        return fallback?.let(Answer::Single) ?: if (question.required) null else Answer.Multi(emptyList())
      }
      return if (selected.size >= maxOf(1, question.minSelections)) Answer.Multi(selected) else null
    }
    return (selected.firstOrNull() ?: fallback)?.let(Answer::Single)
  }

  fun build(questions: List<Question>, drafts: Map<String, QuestionDraft>): Map<String, Answer>? {
    val answers = LinkedHashMap<String, Answer>()
    for (question in questions) {
      val draft = drafts[question.id]
      val answer = resolve(question, draft)
      if (answer == null) {
        if (question.optional && draft?.attachmentsBlocked != true) continue
        return null
      }
      answers[question.id] = answer
    }
    return answers
  }

  private fun resolveOption(question: Question, value: String): String? {
    if (question.options.any { it.value == value }) return value
    val label = value.trim()
    return label.takeIf { it.isNotEmpty() && question.options.any { option -> option.value == null && option.label.trim() == it } }
  }

  private fun selectedValues(question: Question, values: List<String>?): List<String> =
    values.orEmpty().mapNotNull { resolveOption(question, it) }.distinct()
}
