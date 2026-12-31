package dev.deepu.fast.core.present.derive

import dev.deepu.fast.core.RuntimeRequestId
import dev.deepu.fast.core.auth.Grant
import dev.deepu.fast.core.domain.ApprovalOption
import dev.deepu.fast.core.domain.Question
import dev.deepu.fast.core.domain.QuestionOption
import dev.deepu.fast.core.domain.RequestKind
import dev.deepu.fast.core.domain.RequestStatus
import dev.deepu.fast.core.domain.ResponseCapability
import dev.deepu.fast.core.domain.RuntimeRequest
import dev.deepu.fast.core.domain.ThreadState
import dev.deepu.fast.core.engine.blob.ModelBlobs
import dev.deepu.fast.core.outbox.AnswerValue
import dev.deepu.fast.core.outbox.ApprovalDecision
import dev.deepu.fast.core.outbox.RequestRecord
import dev.deepu.fast.core.outbox.RequestShown
import dev.deepu.fast.core.outbox.ShownCard
import dev.deepu.fast.core.present.ApprovalCard
import dev.deepu.fast.core.present.ApprovalChoice
import dev.deepu.fast.core.present.ChoiceKind
import dev.deepu.fast.core.present.OperationModel
import dev.deepu.fast.core.present.QuestionCard
import dev.deepu.fast.core.present.QuestionChoice
import dev.deepu.fast.core.present.QuestionPrompt
import dev.deepu.fast.core.present.RequestCard
import dev.deepu.fast.core.present.RequestType
import dev.deepu.fast.core.present.Requirement
import dev.deepu.fast.core.present.WaitingCard
import dev.deepu.fast.core.present.freesItsCard

internal class RequestCards(private val grant: Grant = Grant()) {
  private class Version(val shown: RequestShown, val key: String)

  private var versions = HashMap<String, Version>()
  private var last: List<RequestCard> = emptyList()

  fun derive(state: ThreadState, current: Boolean, operations: (RuntimeRequestId) -> OperationModel?): List<RequestCard> {
    val pending = ArrayList<RuntimeRequest>()
    state.requests.forEach { if (it.status == RequestStatus.Pending && it.kind != RequestKind.AuthRefresh && it.kind != RequestKind.DynamicToolCall) pending.add(it) }
    if (pending.isEmpty()) {
      versions = HashMap()
      return if (last.isEmpty()) last else emptyList<RequestCard>().also { last = it }
    }
    pending.sortBy { it.createdAt.epochMs.coerceAtLeast(0L) }
    val next = HashMap<String, Version>(pending.size * 2)
    val cards = ArrayList<RequestCard>(pending.size)
    for (request in pending) {
      val record = RequestShown.find(state, request.id) ?: continue
      val prior = versions[request.id.value]
      val version = if (prior != null && prior.shown == record.shown) prior else Version(record.shown, keyOf(record.shown))
      next[request.id.value] = version
      val operation = operations(request.id)
      val open = operation == null || operation.freesItsCard
      cards.add(card(record, version.key, operation, current && open && answerable(record, grant)))
    }
    versions = next
    val previous = last
    if (previous.size == cards.size && previous.indices.all { same(previous[it], cards[it]) }) return previous
    last = cards
    return cards
  }

  private fun same(a: RequestCard, b: RequestCard): Boolean =
    a.key == b.key && a.operation == b.operation && a.answerable == b.answerable && a::class == b::class &&
      (a !is ApprovalCard || a.title == (b as ApprovalCard).title)

  private fun card(record: RequestRecord, key: String, operation: OperationModel?, answerable: Boolean): RequestCard {
    val shown = record.shown
    val request = shown.request
    return when (val card = shown.card) {
      null -> WaitingCard(key, request.id, operation)
      is ShownCard.Approval ->
        ApprovalCard(
          key = key,
          request = request.id,
          operation = operation,
          answerable = answerable,
          type = typeOf(card.kind),
          title = record.item?.header?.title ?: card.appName,
          prompt = card.prompt,
          reason = card.reason,
          appName = card.appName,
          pushHooks = card.pushHooks,
          fullAccessOverride = card.fullAccessOverride,
          choices = choices(card, shown, operation, grant.remembersProjectApprovals),
          takesFeedback = answerable && (request.capability as? ResponseCapability.Live)?.supportsFeedback == true,
          shown = shown,
        )
      is ShownCard.Input ->
        QuestionCard(
          key = key,
          request = request.id,
          operation = operation,
          answerable = answerable,
          prompts = card.questions.map(::prompt),
          dismissible = messageMode(request, card),
          shown = shown,
        )
    }
  }

  companion object {
    private const val FNV_OFFSET = 0xcbf29ce484222325uL
    private const val FNV_PRIME = 0x100000001b3uL

    private val DEFAULT_DECISIONS = listOf(ApprovalDecision.Accept, ApprovalDecision.AcceptForSession, ApprovalDecision.Decline)

    fun answerable(record: RequestRecord, grant: Grant): Boolean {
      val shown = record.shown
      val request = shown.request
      if (request.status != RequestStatus.Pending) return false
      return when (val card = shown.card) {
        null -> false
        is ShownCard.Input -> request.capability is ResponseCapability.Live || messageMode(request, card)
        is ShownCard.Approval -> request.capability is ResponseCapability.Live && hasContext(card) && choices(card, shown, null, grant.remembersProjectApprovals).isNotEmpty()
      }
    }

    /** Whether the card [shown] offers [decision] under [grant], by the same rule that draws its buttons. */
    fun offers(shown: RequestShown, decision: ApprovalDecision, grant: Grant): Boolean {
      val card = shown.card as? ShownCard.Approval ?: return false
      return choices(card, shown, null, grant.remembersProjectApprovals).any { decisionOf(it.kind) == decision }
    }

    fun kindOf(decision: ApprovalDecision): ChoiceKind =
      when (decision) {
        ApprovalDecision.Accept -> ChoiceKind.AllowOnce
        ApprovalDecision.AcceptForSession -> ChoiceKind.AllowForSession
        ApprovalDecision.AcceptAlways -> ChoiceKind.AllowAlways
        ApprovalDecision.Decline -> ChoiceKind.Decline
        ApprovalDecision.Cancel -> ChoiceKind.Cancel
      }

    fun decisionOf(kind: ChoiceKind): ApprovalDecision =
      when (kind) {
        ChoiceKind.AllowOnce -> ApprovalDecision.Accept
        ChoiceKind.AllowForSession -> ApprovalDecision.AcceptForSession
        ChoiceKind.AllowAlways -> ApprovalDecision.AcceptAlways
        ChoiceKind.Decline -> ApprovalDecision.Decline
        ChoiceKind.Cancel -> ApprovalDecision.Cancel
      }

    fun hostLabel(card: ShownCard.Approval, decision: ApprovalDecision): String? =
      card.options?.firstOrNull { it.decision == decision.wire }?.let(::label)

    fun optionLabel(question: Question, value: String): String? = question.options.firstOrNull { valueOf(it) == value }?.label

    private fun messageMode(request: RuntimeRequest, card: ShownCard.Input): Boolean =
      card.messageResponseMode || request.capability == ResponseCapability.Message

    private fun hasContext(card: ShownCard.Approval): Boolean = !card.prompt.isNullOrBlank() || !card.reason.isNullOrBlank() || card.pushHooks != null

    private fun choices(card: ShownCard.Approval, shown: RequestShown, holder: OperationModel?, remembersProject: Boolean): List<ApprovalChoice> {
      val request = shown.request
      val options = card.options
      if (options == null) {
        if (request.capability !is ResponseCapability.Live || !hasContext(card)) return emptyList()
        return DEFAULT_DECISIONS.map { ApprovalChoice(kindOf(it), null, null, request.id, shown, holder) }
      }
      val out = ArrayList<ApprovalChoice>(options.size)
      for (option in options) {
        if (option.projectScope && !remembersProject) continue
        val decision = ApprovalDecision.entries.firstOrNull { it.wire == option.decision } ?: continue
        out.add(ApprovalChoice(kindOf(decision), label(option), option.warning?.trim()?.ifEmpty { null }, request.id, shown, holder))
      }
      return out
    }

    private fun keyOf(shown: RequestShown): String {
      var hash = FNV_OFFSET
      for (byte in ModelBlobs.shown.encode(shown).shared()) hash = (hash xor byte.toUByte().toULong()) * FNV_PRIME
      return "${shown.request.id.value}#${hash.toString(16)}"
    }

    private fun label(option: ApprovalOption): String? = option.label?.trim()?.ifEmpty { null }

    private fun valueOf(option: QuestionOption): String = option.value ?: option.label.trim()

    private fun prompt(question: Question): QuestionPrompt =
      QuestionPrompt(
        id = question.id,
        header = question.header,
        prompt = question.question,
        requirement =
          when (question.required) {
            true -> Requirement.Required
            false -> Requirement.Optional
            null -> Requirement.Unstated
          },
        multiple = question.multiSelect,
        minSelections = question.minSelections,
        maxSelections = question.maxSelections,
        allowsCustom = question.allowCustomAnswer,
        initial = question.initialAnswer?.let(AnswerValue::Single),
        choices = question.options.map { QuestionChoice(valueOf(it), it.label, it.description) },
      )

    private fun typeOf(kind: RequestKind): RequestType =
      when (kind) {
        RequestKind.Command -> RequestType.Command
        RequestKind.FileChange -> RequestType.FileChange
        RequestKind.FileRead -> RequestType.FileRead
        RequestKind.Permission -> RequestType.Permission
        RequestKind.McpElicitation -> RequestType.McpElicitation
        RequestKind.UserInput -> RequestType.UserInput
        RequestKind.DynamicToolCall -> RequestType.DynamicToolCall
        RequestKind.AuthRefresh -> RequestType.AuthRefresh
        RequestKind.Unknown -> RequestType.Other
      }
  }
}
