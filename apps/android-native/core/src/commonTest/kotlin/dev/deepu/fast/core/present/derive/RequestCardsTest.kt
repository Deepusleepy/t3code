package dev.deepu.fast.core.present.derive

import dev.deepu.fast.core.RuntimeRequestId
import dev.deepu.fast.core.ThreadId
import dev.deepu.fast.core.auth.Grant
import dev.deepu.fast.core.engine.blob.ModelBlobs
import dev.deepu.fast.core.domain.ThreadState
import dev.deepu.fast.core.engine.ControlOutcome
import dev.deepu.fast.core.outbox.AnswerValue
import dev.deepu.fast.core.outbox.ApprovalDecision
import dev.deepu.fast.core.outbox.ControlCommand
import dev.deepu.fast.core.outbox.OperationKind
import dev.deepu.fast.core.outbox.Receipt
import dev.deepu.fast.core.outbox.ReceiptStatus
import dev.deepu.fast.core.outbox.RequestShown
import dev.deepu.fast.core.outbox.ShownCard
import dev.deepu.fast.core.persist.OperationId
import dev.deepu.fast.core.present.AnsweredPrompt
import dev.deepu.fast.core.present.ApprovalCard
import dev.deepu.fast.core.present.ChoiceKind
import dev.deepu.fast.core.present.DecisionSummary
import dev.deepu.fast.core.present.OperationModel
import dev.deepu.fast.core.present.OperationPhase
import dev.deepu.fast.core.present.Operations
import dev.deepu.fast.core.present.QuestionCard
import dev.deepu.fast.core.present.RequestCard
import dev.deepu.fast.core.present.RequestType
import dev.deepu.fast.core.present.Requirement
import dev.deepu.fast.core.present.WaitingCard
import dev.deepu.fast.core.present.shown
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

class RequestCardsTest {
  private val retained = TypedFeed.load("requests-retained.json")

  private fun cards(state: ThreadState, current: Boolean = true, operations: (RuntimeRequestId) -> OperationModel? = { null }) = RequestCards().derive(state, current, operations)

  private fun List<RequestCard>.of(id: String): RequestCard = single { it.request.value == id }

  @Test
  fun aRequestWithNoContextOrNoLiveCapabilityIsShownAndNotAnswerable() {
    val cards = cards(retained)
    assertEquals(listOf("rq1", "rq2", "rq3", "rq4", "rq5", "rq6"), cards.map { it.request.value })

    val noContext = assertIs<ApprovalCard>(cards.of("rq6"))
    assertTrue(noContext.choices.isEmpty())
    assertFalse(noContext.answerable)
    assertFalse(noContext.takesFeedback)

    val notResumable = assertIs<ApprovalCard>(cards.of("rq4"))
    assertEquals(listOf("Allow"), notResumable.choices.map { it.label })
    assertFalse(notResumable.answerable)
    assertFalse(notResumable.takesFeedback)

    assertFalse(assertIs<QuestionCard>(cards.of("rq5")).answerable)
    assertFalse(assertIs<WaitingCard>(cards.of("rq3")).answerable)

    assertTrue(cards.of("rq1").answerable)
    assertTrue(cards.of("rq2").answerable)
    for (card in cards) assertEquals(card.answerable, RequestCards.answerable(RequestShown.find(retained, card.request)!!, Grant()), card.request.value)
  }

  @Test
  fun theShownCardIsTheSelectedOneWhilePendingElseTheFirstAnswerable() {
    val all = cards(retained)
    val list = listOf(all.of("rq3"), all.of("rq4"), all.of("rq2"), all.of("rq1"))
    assertEquals("rq2", list.shown(null)?.request?.value, "a card that cannot be answered never stands in front")
    assertEquals("rq4", list.shown(RuntimeRequestId("rq4"))?.request?.value)
    assertEquals("rq2", list.shown(RuntimeRequestId("rq-gone"))?.request?.value, "a selection that left falls back to the first answerable")
    assertEquals("rq3", listOf(all.of("rq3"), all.of("rq4")).shown(null)?.request?.value)
    assertNull(emptyList<RequestCard>().shown(null))
  }

  @Test
  fun requestsOutsideTheVisibleWindowKeepTheirContextAndWarnings() {
    val cards = cards(retained)
    val approval = assertIs<ApprovalCard>(cards.of("rq1"))
    assertEquals("Delete build cache?", approval.prompt)
    assertEquals(listOf(Triple("Delete", "Removes 2 GB", ChoiceKind.AllowOnce), Triple("Keep", null, ChoiceKind.Decline)), approval.choices.map { Triple(it.label, it.warning, it.kind) })

    val question = assertIs<QuestionCard>(cards.of("rq2"))
    val prompt = question.prompts.single()
    assertEquals("Branch name?", prompt.prompt)
    assertEquals(AnswerValue.Single("feature/x"), prompt.initial)
    assertEquals(Requirement.Optional, prompt.requirement)
  }

  @Test
  fun pendingRequestsBecomeApprovalAndQuestionCards() {
    val cards = cards(TypedFeed.load("requests.json"))
    assertEquals(listOf("rq1", "rq2", "rq3"), cards.map { it.request.value }, "an auth refresh is the host's to handle and never shows a card")

    val command = assertIs<ApprovalCard>(cards[0])
    assertNull(command.title)
    assertEquals(RequestType.Command, command.type)
    assertEquals("Run tests?", command.prompt)
    assertEquals("Touches the network", command.reason)
    assertEquals(listOf(ChoiceKind.AllowOnce to "Allow", ChoiceKind.Decline to "Decline"), command.choices.map { it.kind to it.label })
    assertTrue(command.takesFeedback)

    val question = assertIs<QuestionCard>(cards[1])
    assertTrue(question.dismissible)
    assertEquals(listOf("Which OS?", "Which checks?"), question.prompts.map { it.prompt })
    assertEquals("android", question.prompts[0].choices.single().value)
    assertTrue(question.prompts[1].multiple)
    assertEquals(1, question.prompts[1].minSelections)
    assertEquals(listOf("Unit", "UI"), question.prompts[1].choices.map { it.value })

    val edit = assertIs<ApprovalCard>(cards[2])
    assertEquals(listOf(ChoiceKind.AllowOnce to null, ChoiceKind.AllowForSession to null, ChoiceKind.Decline to null), edit.choices.map { it.kind to it.label })
    assertFalse(edit.takesFeedback)
  }

  @Test
  fun aRequestShownTwiceShowsAndChecksItsLatestCardOfItsOwnKind() {
    val root = Json.parseToJsonElement(FeedFixtures.resource("requests.json")) as JsonObject
    val later =
      Json.parseToJsonElement(
        """[
          {"id": "i5", "runId": "r1", "type": "approval_request", "status": "waiting", "requestId": "rq1", "requestKind": "command", "prompt": "Run all tests?", "at": 4},
          {"id": "i6", "runId": "r1", "type": "user_input_request", "status": "waiting", "requestId": "rq1", "questions": [{"id": "q1", "header": "H", "question": "Not this", "options": []}], "at": 5}
        ]""",
      ) as JsonArray
    val state = TypedFeed.state(JsonObject(root + ("items" to JsonArray((root["items"] as JsonArray) + later))))
    assertEquals("Run all tests?", assertIs<ApprovalCard>(cards(state).of("rq1")).prompt)
    assertEquals("i5", RequestShown.find(state, RuntimeRequestId("rq1"))?.item?.header?.id?.value)
  }

  @Test
  fun aCardIsNotAnswerableWhileTheThreadIsNotCurrentOrADecisionIsInFlight() {
    assertTrue(cards(retained, current = false).none { it.answerable })
    val sending = operation(ReceiptStatus.Sending)
    val failed = operation(ReceiptStatus.Rejected("nope"), ControlOutcome.RetryOffered)
    assertEquals(OperationPhase.Rejected, failed.phase)
    val cards = cards(retained) { if (it.value == "rq1") sending else if (it.value == "rq2") failed else null }
    assertFalse(cards.of("rq1").answerable)
    assertSame(sending, cards.of("rq1").operation)
    assertTrue(cards.of("rq2").answerable)
  }

  @Test
  fun aCardKeepsItsKeyUntilWhatItShowsChanges() {
    val requests = RequestCards()
    val first = requests.derive(retained, true) { null }
    assertSame(first, requests.derive(retained, true) { null })

    val changed = TypedFeed.state(edited("requests-retained.json", "i1", "prompt", "Delete everything?"))
    val second = requests.derive(changed, true) { null }
    assertNotEquals(first.of("rq1").key, second.of("rq1").key)
    assertEquals(first.of("rq2").key, second.of("rq2").key)
    assertNotEquals(first, second)
  }

  @Test
  fun aNewPresenterKeysAnUnchangedCardAsBeforeAndAReplacedOneAnew() {
    val before = RequestCards().derive(retained, true) { null }
    val changed = TypedFeed.state(edited("requests-retained.json", "i1", "prompt", "Delete everything?"))

    assertEquals(before.map { it.key }, cards(retained).map { it.key })
    val replaced = cards(changed)
    assertEquals(before.of("rq1").request, replaced.of("rq1").request)
    assertNotEquals(before.of("rq1").key, replaced.of("rq1").key)
    assertEquals(before.of("rq2").key, replaced.of("rq2").key)
  }

  @Test
  fun noPendingRequestShowsNoCards() {
    val settled = TypedFeed.load("settled-turn.json")
    assertTrue(cards(settled).isEmpty())
    assertNull(RequestShown.find(settled, RuntimeRequestId("rq1")))
  }

  @Test
  fun aDecisionSummaryNamesWhatTheUserChoseByItsLabels() {
    val state = TypedFeed.load("requests.json")
    val question = assertNotNull(RequestShown.find(state, RuntimeRequestId("rq2"))).shown
    val answers = mapOf("q1" to AnswerValue.Single("android"), "q2" to AnswerValue.Multi(listOf("Unit", "smoke only")))
    val answer = OperationKind.Control(ControlCommand.Answer(ThreadId("t1"), RuntimeRequestId("rq2"), answers), question)
    assertEquals(
      DecisionSummary.Answer(listOf(AnsweredPrompt("Which OS?", listOf("Android")), AnsweredPrompt("Which checks?", listOf("Unit", "smoke only")))),
      Operations.describe(Receipt(OperationId("op"), ThreadId("t1"), answer, ReceiptStatus.Sending), null)!!.decision,
    )
    val approval = assertNotNull(RequestShown.find(state, RuntimeRequestId("rq1"))).shown
    val respond = OperationKind.Control(ControlCommand.Respond(ThreadId("t1"), RuntimeRequestId("rq1"), ApprovalDecision.Accept, null), approval)
    assertEquals(DecisionSummary.Respond(ChoiceKind.AllowOnce, "Allow", null), Operations.describe(Receipt(OperationId("op"), ThreadId("t1"), respond, ReceiptStatus.Sending), null)!!.decision)
  }

  private fun operation(status: ReceiptStatus, outcome: ControlOutcome? = null): OperationModel {
    val command = ControlCommand.Respond(ThreadId("t1"), RuntimeRequestId("rq1"), ApprovalDecision.Accept, null)
    return Operations.describe(Receipt(OperationId("op"), ThreadId("t1"), OperationKind.Control(command, null), status), outcome)!!
  }

  private fun edited(name: String, itemId: String, key: String, value: String): JsonObject {
    val root = Json.parseToJsonElement(FeedFixtures.resource(name)) as JsonObject
    val retained =
      (root["retained"] as JsonArray).map {
        val item = it as JsonObject
        if ((item["id"] as JsonPrimitive).content == itemId) JsonObject(item + (key to JsonPrimitive(value))) else item
      }
    return JsonObject(root + ("retained" to JsonArray(retained)))
  }

  @Test
  fun aProjectWideApprovalIsOfferedOnlyToACredentialThatMayChangeSettingsAndStaysInTheDecisionsIdentity() {
    val state =
      TypedFeed.inline(
        """
        {"runs": [{"id": "r1", "ordinal": 1, "status": "waiting", "startedAt": 0}],
         "items": [{"id": "i1", "runId": "r1", "type": "approval_request", "status": "waiting", "requestId": "rq1", "requestKind": "permission", "prompt": "Use the T3 tools?",
           "options": [{"decision": "accept", "label": "Allow"}, {"decision": "acceptAlways", "label": "Always allow in this project", "scope": "project"}, {"decision": "decline", "label": "Deny"}]}],
         "runtimeRequests": [{"id": "rq1", "kind": "permission", "status": "pending", "responseCapability": {"type": "live", "providerSessionId": "ps1"}, "createdAt": 1}]}
        """,
      )
    fun offered(scopes: List<String>?): List<String?> {
      val grant = Grant().also { grant -> scopes?.let(grant::learn) }
      return assertIs<ApprovalCard>(RequestCards(grant).derive(state, true) { null }.single()).choices.map { it.label }
    }
    val all = listOf("Allow", "Always allow in this project", "Deny")
    assertEquals(listOf("Allow", "Deny"), offered(listOf("orchestration:read", "orchestration:operate")))
    assertEquals(all, offered(listOf("orchestration:read", "orchestration:operate", "settings:write")))
    assertEquals(all, offered(emptyList()))
    assertEquals(all, offered(null))

    val shown = RequestShown.of(state, RuntimeRequestId("rq1"))!!
    assertEquals(listOf(false, true, false), (shown.card as ShownCard.Approval).options!!.map { it.projectScope })
    assertEquals(shown, ModelBlobs.shown.decode(ModelBlobs.shown.encode(shown)))
  }
}
