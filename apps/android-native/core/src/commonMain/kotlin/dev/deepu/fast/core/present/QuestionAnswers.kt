package dev.deepu.fast.core.present

import dev.deepu.fast.core.outbox.AnswerValue

/** What the user has picked and typed for one prompt so far. [custom] null: the prompt takes no typed answer or none was typed. */
data class QuestionDraft(val selected: List<String> = emptyList(), val custom: String? = null)

/** The host's rules for answering a question card's prompts: what counts as selected, and when a set of drafts is a complete answer. */
object QuestionAnswers {
  fun seed(prompts: List<QuestionPrompt>, drafts: Map<String, QuestionDraft>): Map<String, QuestionDraft> {
    val seeds = prompts.filter { it.allowsCustom && it.initial is AnswerValue.Single && it.id !in drafts }
    if (seeds.isEmpty()) return drafts
    return drafts + seeds.associate { it.id to QuestionDraft(custom = (it.initial as AnswerValue.Single).value) }
  }

  fun isSelected(prompt: QuestionPrompt, draft: QuestionDraft?, value: String): Boolean {
    if (prompt.allowsCustom && !draft?.custom?.trim().isNullOrEmpty()) return false
    val resolved = resolveChoice(prompt, value) ?: return false
    return resolved in selectedValues(prompt, draft?.selected)
  }

  fun toggle(prompt: QuestionPrompt, draft: QuestionDraft?, value: String): QuestionDraft {
    val resolved = resolveChoice(prompt, value) ?: return draft ?: QuestionDraft()
    if (!prompt.multiple) return QuestionDraft(selected = listOf(resolved), custom = "")
    val selected = selectedValues(prompt, draft?.selected)
    return QuestionDraft(selected = if (resolved in selected) selected - resolved else selected + resolved, custom = "")
  }

  fun setCustom(prompt: QuestionPrompt, draft: QuestionDraft?, custom: String): QuestionDraft {
    if (!prompt.allowsCustom) return draft ?: QuestionDraft()
    val keep = if (prompt.initial != null || custom.trim().isNotEmpty()) emptyList() else selectedValues(prompt, draft?.selected)
    return QuestionDraft(selected = keep, custom = custom)
  }

  fun resolve(prompt: QuestionPrompt, draft: QuestionDraft?): AnswerValue? {
    val required = prompt.requirement == Requirement.Required
    val selectionsRequired = prompt.multiple && required && prompt.minSelections > 0
    val custom =
      when {
        !prompt.allowsCustom -> null
        prompt.initial != null -> draft?.custom
        else -> draft?.custom?.trim()?.ifEmpty { null }
      }
    if (!custom.isNullOrEmpty() && !selectionsRequired) return AnswerValue.Single(custom)
    if (prompt.requirement == Requirement.Optional && prompt.choices.isEmpty()) return AnswerValue.Single("")
    val selected = selectedValues(prompt, draft?.selected)
    if (prompt.multiple) {
      if (selected.isEmpty()) {
        if (selectionsRequired) return null
        return custom?.let(AnswerValue::Single) ?: if (required) null else AnswerValue.Multi(emptyList())
      }
      return if (selected.size >= maxOf(1, prompt.minSelections)) AnswerValue.Multi(selected) else null
    }
    return (selected.firstOrNull() ?: custom)?.let(AnswerValue::Single)
  }

  /** Null until every prompt that needs an answer has one. */
  fun build(prompts: List<QuestionPrompt>, drafts: Map<String, QuestionDraft>): Map<String, AnswerValue>? {
    val answers = LinkedHashMap<String, AnswerValue>()
    for (prompt in prompts) {
      val answer = resolve(prompt, drafts[prompt.id])
      if (answer == null) {
        if (prompt.requirement == Requirement.Optional) continue
        return null
      }
      answers[prompt.id] = answer
    }
    return answers
  }

  private fun resolveChoice(prompt: QuestionPrompt, value: String): String? {
    if (prompt.choices.any { it.value == value }) return value
    val trimmed = value.trim()
    return trimmed.takeIf { it.isNotEmpty() && prompt.choices.any { choice -> choice.value == it } }
  }

  private fun selectedValues(prompt: QuestionPrompt, values: List<String>?): List<String> = values.orEmpty().mapNotNull { resolveChoice(prompt, it) }.distinct()
}
