package dev.deepu.fast.core.present.derive

import dev.deepu.fast.core.RuntimeRequestId
import dev.deepu.fast.core.domain.ApprovalOption
import dev.deepu.fast.core.domain.Question
import dev.deepu.fast.core.domain.RequestKind
import dev.deepu.fast.core.domain.RequestStatus
import dev.deepu.fast.core.domain.ResponseCapability
import dev.deepu.fast.core.domain.RuntimeRequest
import dev.deepu.fast.core.domain.ThreadState
import dev.deepu.fast.core.outbox.AnswerValue
import dev.deepu.fast.core.outbox.ApprovalDecision
import dev.deepu.fast.core.outbox.RequestRecord
import dev.deepu.fast.core.outbox.RequestShown
import dev.deepu.fast.core.outbox.ShownCard
import dev.deepu.fast.core.present.ApprovalCard
import dev.deepu.fast.core.present.ApprovalChoice
import dev.deepu.fast.core.present.OperationModel
import dev.deepu.fast.core.present.OperationPhase
import dev.deepu.fast.core.present.QuestionCard
import dev.deepu.fast.core.present.QuestionChoice
import dev.deepu.fast.core.present.QuestionPrompt
import dev.deepu.fast.core.present.RequestCard
import dev.deepu.fast.core.present.WaitingCard

internal class RequestCards {
  private class Version(val shown: RequestShown, val n: Int, val key: String)

  private var versions = HashMap<String, Version>()
  private var last: List<RequestCard> = emptyList()

  fun derive(state: ThreadState, current: Boolean, operations: (RuntimeRequestId) -> OperationModel?): List<RequestCard> {
    val pending = ArrayList<RuntimeRequest>()
    state.requests.forEach { if (it.status == RequestStatus.Pending) pending.add(it) }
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
      val version =
        when {
          prior == null -> Version(record.shown, 0, "${request.id.value}#0")
          prior.shown == record.shown -> prior
          else -> Version(record.shown, prior.n + 1, "${request.id.value}#${prior.n + 1}")
        }
      next[request.id.value] = version
      val operation = operations(request.id)
      val open = operation == null || operation.phase == OperationPhase.Failed || operation.phase == OperationPhase.Over
      cards.add(card(record, version.key, operation, current && open && answerable(record)))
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
          title = record.item?.header?.title ?: card.appName ?: kindLabel(card.kind),
          prompt = card.prompt,
          reason = card.reason,
          appName = card.appName,
          choices = choices(card, shown),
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
    private val DEFAULT_DECISIONS = listOf(ApprovalDecision.Accept, ApprovalDecision.AcceptForSession, ApprovalDecision.Decline)

    fun answerable(record: RequestRecord): Boolean {
      val shown = record.shown
      val request = shown.request
      if (request.status != RequestStatus.Pending) return false
      return when (val card = shown.card) {
        null -> false
        is ShownCard.Input -> request.capability is ResponseCapability.Live || messageMode(request, card)
        is ShownCard.Approval -> request.capability is ResponseCapability.Live && hasContext(card) && choices(card, shown).isNotEmpty()
      }
    }

    fun defaultLabel(decision: ApprovalDecision): String =
      when (decision) {
        ApprovalDecision.Accept -> "Allow once"
        ApprovalDecision.AcceptForSession -> "Allow session"
        ApprovalDecision.AcceptAlways -> "Always allow"
        ApprovalDecision.Decline -> "Decline"
        ApprovalDecision.Cancel -> "Cancel"
      }

    fun choiceLabel(card: ShownCard.Approval, decision: ApprovalDecision): String? {
      val options = card.options ?: return if (decision in DEFAULT_DECISIONS) defaultLabel(decision) else null
      return options.firstOrNull { it.decision == decision.wire }?.let(::label)
    }

    private fun messageMode(request: RuntimeRequest, card: ShownCard.Input): Boolean =
      card.messageResponseMode || request.capability == ResponseCapability.Message

    private fun hasContext(card: ShownCard.Approval): Boolean = !card.prompt.isNullOrBlank() || !card.reason.isNullOrBlank()

    private fun choices(card: ShownCard.Approval, shown: RequestShown): List<ApprovalChoice> {
      val request = shown.request
      val options = card.options
      if (options == null) {
        if (request.capability !is ResponseCapability.Live || !hasContext(card)) return emptyList()
        return DEFAULT_DECISIONS.map { ApprovalChoice(defaultLabel(it), null, it, request.id, shown) }
      }
      val out = ArrayList<ApprovalChoice>(options.size)
      for (option in options) {
        val decision = ApprovalDecision.entries.firstOrNull { it.wire == option.decision } ?: continue
        out.add(ApprovalChoice(label(option), option.warning?.trim()?.ifEmpty { null }, decision, request.id, shown))
      }
      return out
    }

    private fun label(option: ApprovalOption): String = option.label?.trim()?.ifEmpty { null } ?: option.decision

    private fun prompt(question: Question): QuestionPrompt =
      QuestionPrompt(
        id = question.id,
        header = question.header,
        prompt = question.question,
        optional = question.required == false,
        required = question.required == true,
        multiple = question.multiSelect,
        minSelections = question.minSelections,
        allowsCustom = question.allowCustomAnswer,
        initial = question.initialAnswer?.let(AnswerValue::Single),
        choices = question.options.map { QuestionChoice(it.value ?: it.label.trim(), it.label, it.description) },
      )

    private fun kindLabel(kind: RequestKind): String =
      when (kind) {
        RequestKind.Command -> "command"
        RequestKind.FileChange -> "file-change"
        RequestKind.FileRead -> "file-read"
        RequestKind.Permission -> "permission"
        RequestKind.McpElicitation -> "mcp-elicitation"
        RequestKind.UserInput -> "user_input"
        RequestKind.DynamicToolCall -> "dynamic_tool_call"
        RequestKind.AuthRefresh -> "auth_refresh"
        RequestKind.Unknown -> "request"
      }
  }
}
