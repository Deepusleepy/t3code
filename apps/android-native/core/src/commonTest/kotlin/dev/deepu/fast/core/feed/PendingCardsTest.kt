package dev.deepu.fast.core.feed

import dev.deepu.fast.core.model.Answer
import dev.deepu.fast.core.model.ApprovalCard
import dev.deepu.fast.core.model.ApprovalDecision
import dev.deepu.fast.core.model.ApprovalOption
import dev.deepu.fast.core.model.Question
import dev.deepu.fast.core.model.QuestionCard
import dev.deepu.fast.core.model.QuestionOption
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

class PendingCardsTest {
  private val pending = DefaultFeedDeriver().derive(FeedFixtures.load("requests-retained.json"), null).pending

  @Test
  fun requestsOutsideTheVisibleWindowKeepTheirContextAndWarnings() {
    val approval = assertIs<ApprovalCard>(pending.single { it.requestId.value == "rq1" })
    assertEquals("Delete build cache?", approval.detail)
    assertEquals(
      listOf(ApprovalOption(ApprovalDecision.Accept, "Delete", "Removes 2 GB"), ApprovalOption(ApprovalDecision.Decline, "Keep")),
      approval.options,
    )
    assertTrue(approval.answerable)

    val question = assertIs<QuestionCard>(pending.single { it.requestId.value == "rq2" })
    val q = question.questions.single()
    assertEquals("Branch name?", q.prompt)
    assertEquals("feature/x", q.initialAnswer)
    assertTrue(q.optional)
    assertTrue(question.answerable)
  }

  @Test
  fun missingContextNeverOffersActionableDefaults() {
    val approval = assertIs<ApprovalCard>(pending.single { it.requestId.value == "rq3" })
    assertTrue(approval.options.isEmpty())
    assertFalse(approval.answerable)
    assertEquals("file-change", approval.title)
  }

  @Test
  fun anApprovalItemWithoutPromptOrReasonGoesToTheHost() {
    val approval = assertIs<ApprovalCard>(pending.single { it.requestId.value == "rq6" })
    assertTrue(approval.options.isEmpty())
    assertFalse(approval.answerable)
    assertFalse(approval.supportsFeedback)
  }

  @Test
  fun requestsWithoutALiveSessionAreShownButNotAnswerable() {
    val approval = assertIs<ApprovalCard>(pending.single { it.requestId.value == "rq4" })
    assertEquals(listOf("Allow"), approval.options.map { it.label })
    assertFalse(approval.answerable)
    assertFalse(approval.supportsFeedback)
    val question = assertIs<QuestionCard>(pending.single { it.requestId.value == "rq5" })
    assertFalse(question.answerable)
    assertEquals(listOf("rq1", "rq2", "rq3", "rq4", "rq5", "rq6"), pending.map { it.requestId.value })
  }
}

class QuestionAnswersTest {
  private fun question(
    options: List<QuestionOption> = listOf(QuestionOption(" Small ", "s", null), QuestionOption("Large", "l", "XL")),
    multiSelect: Boolean = false,
    minSelections: Int = 0,
    required: Boolean = false,
    optional: Boolean = false,
    allowCustomAnswer: Boolean = true,
    initialAnswer: String? = null,
  ) = Question("q", null, "Pick", options, multiSelect, minSelections, required, allowCustomAnswer, initialAnswer, optional)

  @Test
  fun optionsWithoutValuesAnswerWithTheTrimmedLabel() {
    val q = question()
    assertEquals("Small", QuestionAnswers.optionValue(q, 0))
    assertEquals("XL", QuestionAnswers.optionValue(q, 1))
    val draft = QuestionAnswers.toggle(q, null, "Small")
    assertEquals(Answer.Single("Small"), QuestionAnswers.resolve(q, draft))
    assertTrue(QuestionAnswers.isSelected(q, draft, " Small"))
  }

  @Test
  fun minSelectionsGateMultiSelectAnswers() {
    val q = question(multiSelect = true, minSelections = 2, required = true)
    val one = QuestionAnswers.toggle(q, null, "Small")
    assertNull(QuestionAnswers.resolve(q, one))
    assertNull(QuestionAnswers.resolve(q, QuestionAnswers.setCustom(q, one, "both please")))
    val two = QuestionAnswers.toggle(q, one, "XL")
    assertEquals(Answer.Multi(listOf("Small", "XL")), QuestionAnswers.resolve(q, two))
  }

  @Test
  fun emptyOptionalAnswersAreSubmittedAsEmpty() {
    assertEquals(Answer.Multi(emptyList()), QuestionAnswers.resolve(question(multiSelect = true), null))
    assertEquals(Answer.Single(""), QuestionAnswers.resolve(question(options = emptyList(), optional = true), null))
    val answers = QuestionAnswers.build(listOf(question(optional = true)), emptyMap())
    assertEquals(emptyMap(), answers)
    assertNull(QuestionAnswers.build(listOf(question()), emptyMap()))
  }

  @Test
  fun initialAnswersSeedTheDraftAndKeepWhitespace() {
    val q = question(options = emptyList(), initialAnswer = "  keep  ")
    val drafts = QuestionAnswers.seed(listOf(q), emptyMap())
    assertEquals(Answer.Single("  keep  "), QuestionAnswers.resolve(q, drafts.getValue("q")))
    assertEquals(drafts, QuestionAnswers.seed(listOf(q), drafts))
    assertTrue(QuestionAnswers.seed(listOf(q.copy(allowCustomAnswer = false)), emptyMap()).isEmpty())
  }
}
