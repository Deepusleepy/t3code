package dev.deepu.fast.core.feed

import dev.deepu.fast.core.model.ApprovalCard
import dev.deepu.fast.core.model.ApprovalDecision
import dev.deepu.fast.core.model.ApprovalOption
import dev.deepu.fast.core.model.PendingCard
import dev.deepu.fast.core.model.Question
import dev.deepu.fast.core.model.QuestionCard
import dev.deepu.fast.core.model.QuestionOption

internal object PendingCards {
  private val APPROVAL_DEFAULTS =
    listOf(
      ApprovalOption(ApprovalDecision.Accept, "Allow once"),
      ApprovalOption(ApprovalDecision.AcceptForSession, "Allow session"),
      ApprovalOption(ApprovalDecision.Decline, "Decline"),
    )

  fun derive(input: FeedInput, visible: List<Slot>, retained: List<TurnItem>, previous: List<PendingCard>?): List<PendingCard> {
    val pending = input.runtimeRequests.values.filter { it.status == "pending" }.sortedBy { it.createdAtEpochMs ?: 0L }
    if (pending.isEmpty()) return if (previous != null && previous.isEmpty()) previous else emptyList()
    val cards = ArrayList<PendingCard>(pending.size)
    for (request in pending) {
      val capability = request.responseCapability
      val capabilityType = capability?.str("type")
      val requestId = request.id.value
      if (request.kind == "user_input") {
        val item = find(visible, retained) { it is TurnItem.UserInputRequest && it.requestId == requestId } as? TurnItem.UserInputRequest ?: continue
        val messageMode = item.messageResponseMode || capabilityType == "message"
        cards.add(
          QuestionCard(
            requestId = request.id,
            questions = item.questions.map(::question),
            dismissible = messageMode,
            inFlight = false,
            answerable = capabilityType == "live" || messageMode,
          ),
        )
        continue
      }
      if (request.kind == "auth_refresh" || request.kind == "dynamic_tool_call") continue
      val item = find(visible, retained) { it is TurnItem.ApprovalRequest && it.requestId == requestId } as? TurnItem.ApprovalRequest
      val live = capabilityType == "live"
      val hasContext = item != null && (!item.prompt.isNullOrBlank() || !item.reason.isNullOrBlank())
      val options =
        when {
          item == null -> emptyList()
          item.options == null -> if (live && hasContext) APPROVAL_DEFAULTS else emptyList()
          else ->
            item.options.mapNotNull { option ->
              val decision = ApprovalDecision.entries.firstOrNull { it.wire == option.decision } ?: return@mapNotNull null
              ApprovalOption(decision, option.label, option.warning)
            }
        }
      val answerable = live && hasContext && options.isNotEmpty()
      cards.add(
        ApprovalCard(
          requestId = request.id,
          kind = request.kind,
          title = item?.appName ?: request.kind,
          detail = item?.prompt.orEmpty(),
          reason = item?.reason,
          options = options,
          supportsFeedback = answerable && capability?.bool("supportsFeedback") == true,
          inFlight = false,
          answerable = answerable,
        ),
      )
    }
    return if (previous != null && previous == cards) previous else cards
  }

  private inline fun find(visible: List<Slot>, retained: List<TurnItem>, predicate: (TurnItem) -> Boolean): TurnItem? {
    for (index in visible.indices.reversed()) {
      val item = visible[index].item
      if (predicate(item)) return item
    }
    for (index in retained.indices.reversed()) {
      val item = retained[index]
      if (predicate(item)) return item
    }
    return null
  }

  private fun question(spec: QuestionSpec) =
    Question(
      id = spec.id,
      header = spec.header,
      prompt = spec.question,
      options = spec.options.map { QuestionOption(it.label, it.description, it.value) },
      multiSelect = spec.multiSelect,
      minSelections = spec.minSelections,
      required = spec.required,
      allowCustomAnswer = spec.allowCustomAnswer,
      initialAnswer = spec.initialAnswer,
      optional = spec.optional,
    )
}
