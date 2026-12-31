package dev.deepu.fast.core.present

import dev.deepu.fast.core.outbox.AnswerValue
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class QuestionAnswersTest {
  private fun prompt(
    choices: List<QuestionChoice> = listOf(QuestionChoice("Small", " Small ", null), QuestionChoice("XL", "Large", null)),
    multiple: Boolean = false,
    minSelections: Int = 0,
    requirement: Requirement = Requirement.Unstated,
    allowsCustom: Boolean = true,
    initial: AnswerValue? = null,
  ) = QuestionPrompt("q", null, "Pick", requirement, multiple, minSelections, allowsCustom, initial, choices)

  @Test
  fun aChoiceIsPickedByItsValueOrItsTrimmedLabel() {
    val q = prompt()
    val draft = QuestionAnswers.toggle(q, null, "Small")
    assertEquals(AnswerValue.Single("Small"), QuestionAnswers.resolve(q, draft))
    assertTrue(QuestionAnswers.isSelected(q, draft, " Small"))
  }

  @Test
  fun minSelectionsGateMultiSelectAnswers() {
    val q = prompt(multiple = true, minSelections = 2, requirement = Requirement.Required)
    val one = QuestionAnswers.toggle(q, null, "Small")
    assertNull(QuestionAnswers.resolve(q, one))
    assertNull(QuestionAnswers.resolve(q, QuestionAnswers.setCustom(q, one, "both please")))
    val two = QuestionAnswers.toggle(q, one, "XL")
    assertEquals(AnswerValue.Multi(listOf("Small", "XL")), QuestionAnswers.resolve(q, two))
  }

  @Test
  fun emptyOptionalAnswersAreSubmittedAsEmpty() {
    assertEquals(AnswerValue.Multi(emptyList()), QuestionAnswers.resolve(prompt(multiple = true), null))
    assertEquals(AnswerValue.Single(""), QuestionAnswers.resolve(prompt(choices = emptyList(), requirement = Requirement.Optional), null))
    assertEquals(emptyMap(), QuestionAnswers.build(listOf(prompt(requirement = Requirement.Optional)), emptyMap()))
    assertNull(QuestionAnswers.build(listOf(prompt()), emptyMap()))
  }

  @Test
  fun anAnswerThePromptCameWithKeepsItsWhitespace() {
    val q = prompt(choices = emptyList(), initial = AnswerValue.Single("  keep  "))
    assertEquals(AnswerValue.Single("  keep  "), QuestionAnswers.resolve(q, QuestionDraft(custom = "  keep  ")))
  }

  @Test
  fun maxSelectionsAllowsDeselectingButRejectsExcessRestoredAnswers() {
    val q = prompt(multiple = true).copy(maxSelections = 1)
    val one = QuestionAnswers.toggle(q, null, "Small")
    assertEquals(one, QuestionAnswers.toggle(q, one, "XL"))
    assertNull(QuestionAnswers.resolve(q, QuestionDraft(listOf("Small", "XL"))))
    assertTrue(QuestionAnswers.toggle(q, one, "Small").selected.isEmpty())
  }
}
