package dev.deepu.fast.core.engine.blob

import dev.deepu.fast.core.domain.decodeOptions
import dev.deepu.fast.core.domain.encodeOptions
import dev.deepu.fast.core.sidechat.SecretField
import dev.deepu.fast.core.sidechat.SecretRequest
import dev.deepu.fast.core.sidechat.SecretStatus
import dev.deepu.fast.core.ItemId
import dev.deepu.fast.core.MessageId
import dev.deepu.fast.core.ProjectId
import dev.deepu.fast.core.RunId
import dev.deepu.fast.core.RuntimeRequestId
import dev.deepu.fast.core.EnvironmentId
import dev.deepu.fast.core.ThreadId
import dev.deepu.fast.core.domain.ThreadReference
import dev.deepu.fast.core.domain.ApprovalOption
import dev.deepu.fast.core.domain.FullAccessOverride
import dev.deepu.fast.core.domain.GuestAuthor
import dev.deepu.fast.core.domain.LinkedSender
import dev.deepu.fast.core.domain.MessageOrigin
import dev.deepu.fast.core.domain.MessageSender
import dev.deepu.fast.core.domain.PushHookCommand
import dev.deepu.fast.core.domain.PushHooks
import dev.deepu.fast.core.domain.AssistantPhase
import dev.deepu.fast.core.domain.Attachment
import dev.deepu.fast.core.domain.BackgroundKind
import dev.deepu.fast.core.domain.FileAction
import dev.deepu.fast.core.domain.Attempt
import dev.deepu.fast.core.domain.AttemptStatus
import dev.deepu.fast.core.domain.Checkpoint
import dev.deepu.fast.core.domain.CheckpointFile
import dev.deepu.fast.core.domain.DeferredWork
import dev.deepu.fast.core.domain.FileTotals
import dev.deepu.fast.core.domain.Gap
import dev.deepu.fast.core.domain.InputIntent
import dev.deepu.fast.core.domain.InteractionMode
import dev.deepu.fast.core.domain.ItemHeader
import dev.deepu.fast.core.domain.ItemRef
import dev.deepu.fast.core.domain.ItemStatus
import dev.deepu.fast.core.domain.Lineage
import dev.deepu.fast.core.domain.LineageKind
import dev.deepu.fast.core.domain.LoadState
import dev.deepu.fast.core.domain.Message
import dev.deepu.fast.core.domain.MessageRole
import dev.deepu.fast.core.domain.McpSignIn
import dev.deepu.fast.core.domain.PeerRequest
import dev.deepu.fast.core.domain.NoticeLevel
import dev.deepu.fast.core.domain.Page
import dev.deepu.fast.core.domain.Plan
import dev.deepu.fast.core.domain.PlanKind
import dev.deepu.fast.core.domain.PlanStatus
import dev.deepu.fast.core.domain.Question
import dev.deepu.fast.core.domain.QuestionOption
import dev.deepu.fast.core.domain.RawJson
import dev.deepu.fast.core.outbox.RequestShown
import dev.deepu.fast.core.outbox.ShownCard
import dev.deepu.fast.core.domain.RequestKind
import dev.deepu.fast.core.domain.RequestStatus
import dev.deepu.fast.core.domain.ResponseCapability
import dev.deepu.fast.core.domain.Run
import dev.deepu.fast.core.domain.RunStatus
import dev.deepu.fast.core.domain.RuntimeMode
import dev.deepu.fast.core.domain.RuntimeRequest
import dev.deepu.fast.core.domain.Seq
import dev.deepu.fast.core.domain.SettledOverride
import dev.deepu.fast.core.domain.Subagent
import dev.deepu.fast.core.domain.ThreadDeps
import dev.deepu.fast.core.domain.ThreadMeta
import dev.deepu.fast.core.domain.ThreadState
import dev.deepu.fast.core.domain.Timeline
import dev.deepu.fast.core.domain.TodoStep
import dev.deepu.fast.core.domain.TodoStepStatus
import dev.deepu.fast.core.domain.TurnItem
import dev.deepu.fast.core.domain.Visibility
import dev.deepu.fast.core.persist.Blob
import dev.deepu.fast.core.persist.BlobFormatException
import dev.deepu.fast.core.persist.BlobReader

internal object StoredCodes {
  val fileAction = codes(FileAction.Create, FileAction.Edit)
  val runStatus =
    codes(
      RunStatus.Idle, RunStatus.Preparing, RunStatus.Queued, RunStatus.Starting, RunStatus.Running, RunStatus.Waiting, RunStatus.Completed,
      RunStatus.Interrupted, RunStatus.Failed, RunStatus.Cancelled, RunStatus.RolledBack, RunStatus.Unknown,
    )
  val attemptStatus =
    codes(
      AttemptStatus.Pending, AttemptStatus.Running, AttemptStatus.Completed, AttemptStatus.Failed, AttemptStatus.Interrupted, AttemptStatus.Cancelled,
      AttemptStatus.Superseded, AttemptStatus.Unknown,
    )
  val messageRole = codes(MessageRole.User, MessageRole.Assistant, MessageRole.System, MessageRole.Unknown)
  val requestStatus = codes(RequestStatus.Pending, RequestStatus.Resolved, RequestStatus.Expired, RequestStatus.Cancelled, RequestStatus.Unknown)
  val requestKind =
    codes(
      RequestKind.Command, RequestKind.FileChange, RequestKind.FileRead, RequestKind.Permission, RequestKind.McpElicitation, RequestKind.UserInput,
      RequestKind.DynamicToolCall, RequestKind.AuthRefresh, RequestKind.Unknown,
    )
  val planKind = codes(PlanKind.ProposedPlan, PlanKind.TodoList, PlanKind.Unknown)
  val planStatus = codes(PlanStatus.Draft, PlanStatus.Active, PlanStatus.Completed, PlanStatus.Superseded, PlanStatus.Unknown)
  val runtimeMode = codes(RuntimeMode.ApprovalRequired, RuntimeMode.AutoAcceptEdits, RuntimeMode.Auto, RuntimeMode.FullAccess, RuntimeMode.Unknown)
  val interactionMode = codes(InteractionMode.Default, InteractionMode.Plan, InteractionMode.Unknown)
  val settledOverride = codes(SettledOverride.Active, SettledOverride.Settled, SettledOverride.Unknown)
  val itemStatus =
    codes(
      ItemStatus.Idle, ItemStatus.Pending, ItemStatus.Running, ItemStatus.Waiting, ItemStatus.Completed, ItemStatus.Failed, ItemStatus.Cancelled,
      ItemStatus.Interrupted, ItemStatus.Unknown,
    )
  val todoStepStatus = codes(TodoStepStatus.Pending, TodoStepStatus.Running, TodoStepStatus.Completed, TodoStepStatus.Unknown)
  val lineageKind = codes(LineageKind.Listed, LineageKind.Subagent, LineageKind.SideChat, LineageKind.WorkflowStep)
  val fullAccessOverride = codes(FullAccessOverride.AskRule, FullAccessOverride.ProviderCheck)
  val inputIntent = codes(InputIntent.TurnStart, InputIntent.Steer, InputIntent.QueuedTurn, InputIntent.PromotedQueuedToSteer, InputIntent.Unknown)
  val assistantPhase = codes(AssistantPhase.Commentary, AssistantPhase.PartialAnswer, AssistantPhase.FinalAnswer, AssistantPhase.Unknown)
  val noticeLevel = codes(NoticeLevel.Info, NoticeLevel.Warning, NoticeLevel.Error, NoticeLevel.Unknown)
  val backgroundKind = codes(BackgroundKind.Command, BackgroundKind.Monitor, BackgroundKind.Subagent, BackgroundKind.Task, BackgroundKind.PullRequestWatch)
  val secretStatus = codes(SecretStatus.Pending, SecretStatus.Saved, SecretStatus.Declined, SecretStatus.Cancelled)
  val visibility = codes(Visibility.Local, Visibility.Inherited, Visibility.Synthetic, Visibility.Unknown)
}

internal object ThreadBlob {
  internal const val COMPRESSED_MAGIC = 0xB8
  internal const val COMPRESS_MIN_BYTES = 1_024
  private const val COMPRESSED_HEADER_BYTES = 6
  private const val MAX_DECOMPRESSED_BYTES = 64 * 1024 * 1024
  private const val THREAD_BYTES_PER_ITEM = 112

  fun encode(state: ThreadState, format: Int = ModelBlobs.FORMAT): Blob {
    val raw = encodeRaw(state, format)
    val bytes = raw.shared()
    if (bytes.size !in COMPRESS_MIN_BYTES..MAX_DECOMPRESSED_BYTES) return raw
    val compressed = deflateBlobWithHeader(bytes, COMPRESSED_MAGIC, format) ?: return raw
    return Blob.adopt(compressed)
  }

  internal fun encodeRaw(state: ThreadState, format: Int = ModelBlobs.FORMAT): Blob {
    val out = Out(THREAD_BYTES_PER_ITEM * (state.items.size + 1), format)
    write(out, state)
    return out.finish()
  }

  fun decode(blob: Blob, format: Int = ModelBlobs.FORMAT): ThreadState {
    val unpacked = unpack(blob, format)
    val input = In(BlobReader(unpacked, format))
    return read(input).also { input.r.end() }
  }

  private fun unpack(blob: Blob, format: Int): Blob {
    val bytes = blob.shared()
    if (bytes.isEmpty() || (bytes[0].toInt() and 0xFF) != COMPRESSED_MAGIC) return blob
    if (bytes.size < COMPRESSED_HEADER_BYTES) throw BlobFormatException("truncated compressed blob header")
    val foundFormat = bytes[1].toInt() and 0xFF
    if (foundFormat != format) throw BlobFormatException("compressed blob format $foundFormat, expected $format")
    val expectedSize =
      ((bytes[2].toInt() and 0xFF) shl 24) or
        ((bytes[3].toInt() and 0xFF) shl 16) or
        ((bytes[4].toInt() and 0xFF) shl 8) or
        (bytes[5].toInt() and 0xFF)
    if (expectedSize <= 0 || expectedSize > MAX_DECOMPRESSED_BYTES) throw BlobFormatException("invalid decompressed size $expectedSize")
    val bodyLength = bytes.size - COMPRESSED_HEADER_BYTES
    if (bodyLength <= 0) throw BlobFormatException("empty compressed blob")
    return Blob.adopt(inflateBlob(bytes, COMPRESSED_HEADER_BYTES, bodyLength, expectedSize))
  }

  fun write(out: Out, state: ThreadState) {
    val own = state.meta.id.value
    meta(out, state.meta)
    out.time(state.activityAt)
    out.records(state.runs) { run(out, it) }
    out.records(state.messages) { message(out, it) }
    out.records(state.requests) { request(out, it) }
    out.records(state.items) { item(out, it, state.messages) }
    out.records(state.deps.attempts) { attempt(out, it) }
    out.records(state.deps.subagents) { subagent(out, it) }
    out.records(state.deps.plans) { plan(out, it) }
    out.records(state.deps.checkpoints) { checkpoint(out, it) }
    out.w.count(state.deps.inherited.size)
    state.deps.inherited.forEachEntry { key, value ->
      out.id(key)
      item(out, value, state.messages)
    }
    val timeline = state.timeline
    out.opt(timeline.olderCursor)
    out.list(timeline.pages) { page ->
      out.opt(page.cursor)
      out.list(page.refs) { ref(out, it, own) }
    }
    val gap = timeline.gap
    out.bool(gap != null)
    if (gap != null) {
      out.str(gap.cursor)
      ref(out, gap.after, own)
      ref(out, gap.seam, own)
    }
    out.long(state.watermark)
    out.long(state.cursor.value)
    out.long(state.detailsRevision.value)
  }

  fun read(input: In): ThreadState {
    val meta = meta(input)
    val own = meta.id
    val activityAt = input.time()
    val runs = input.records({ run(input) }) { it.id.value }
    val messages = input.records({ message(input) }) { it.id.value }
    val requests = input.records({ request(input) }) { it.id.value }
    val items = input.records({ item(input, messages) }) { it.header.id.value }
    val attempts = input.records({ attempt(input) }) { it.id }
    val subagents = input.records({ subagent(input) }) { it.id }
    val plans = input.records({ plan(input) }) { it.id }
    val checkpoints = input.records({ checkpoint(input) }) { it.id }
    val inheritedSize = input.r.count()
    val inherited =
      if (inheritedSize == 0) dev.deepu.fast.core.domain.RecordMap.empty<TurnItem>()
      else {
        val builder = dev.deepu.fast.core.domain.RecordMap.Builder<TurnItem>(inheritedSize)
        repeat(inheritedSize) {
          val key = input.id()
          builder.put(key, item(input, messages))
        }
        builder.build()
      }
    val olderCursor = input.opt()
    val pages = input.list { Page(input.opt(), input.list { ref(input, own) }) }
    val gap = if (input.bool()) Gap(input.str(), ref(input, own), ref(input, own), LoadState.Idle) else null
    val watermark = input.long()
    val cursor = Seq(input.long())
    return ThreadState(
      meta = meta,
      activityAt = activityAt,
      runs = runs,
      messages = messages,
      requests = requests,
      items = items,
      deps = ThreadDeps(attempts, subagents, plans, checkpoints, inherited),
      timeline = Timeline(olderCursor, LoadState.Idle, pages, gap),
      watermark = watermark,
      cursor = cursor,
      detailsRevision = Seq(input.long()),
    )
  }

  private fun ref(out: Out, ref: ItemRef, own: String) {
    out.bool(ref.source.value == own)
    if (ref.source.value != own) out.id(ref.source.value)
    out.id(ref.item.value)
    out.code(StoredCodes.visibility, ref.visibility)
    out.long(ref.ordinal)
  }

  private fun ref(input: In, own: ThreadId): ItemRef {
    val source = if (input.bool()) own else ThreadId(input.id())
    return ItemRef(source, ItemId(input.id()), input.code(StoredCodes.visibility), input.long())
  }

  private fun meta(out: Out, meta: ThreadMeta) {
    out.id(meta.id.value)
    out.id(meta.projectId.value)
    out.str(meta.title)
    out.id(meta.providerInstanceId)
    out.id(meta.model)
    out.optId(meta.selectionInstanceId)
    out.opt(meta.options?.encodeOptions())
    out.code(StoredCodes.runtimeMode, meta.runtimeMode)
    out.code(StoredCodes.interactionMode, meta.interactionMode)
    out.opt(meta.branch)
    out.opt(meta.worktreePath)
    out.optId(meta.activeProviderThreadId)
    lineage(out, meta.lineage)
    out.time(meta.createdAt)
    out.time(meta.updatedAt)
    out.time(meta.archivedAt)
    out.time(meta.settledAt)
    settledOverride(out, meta.settledOverride)
    out.time(meta.lastVisitedAt)
    out.time(meta.deletedAt)
    out.time(meta.guestLinkUntil)
    reference(out, meta.movedFrom)
    reference(out, meta.launchedFrom)
  }

  private fun meta(input: In): ThreadMeta =
    ThreadMeta(
      id = ThreadId(input.id()),
      projectId = ProjectId(input.id()),
      title = input.str(),
      providerInstanceId = input.id(),
      model = input.id(),
      selectionInstanceId = input.optId(),
      options = decodeOptions(input.opt()),
      runtimeMode = input.code(StoredCodes.runtimeMode),
      interactionMode = input.code(StoredCodes.interactionMode),
      branch = input.opt(),
      worktreePath = input.opt(),
      activeProviderThreadId = input.optId(),
      lineage = lineage(input),
      createdAt = input.time(),
      updatedAt = input.time(),
      archivedAt = input.time(),
      settledAt = input.time(),
      settledOverride = settledOverride(input),
      lastVisitedAt = input.time(),
      deletedAt = input.time(),
      guestLinkUntil = input.time(),
      movedFrom = reference(input),
      launchedFrom = reference(input),
    )

  fun reference(out: Out, value: ThreadReference?) {
    out.optId(value?.threadId?.value)
    if (value == null) return
    out.optId(value.environmentId?.value)
    out.opt(value.title)
  }

  fun reference(input: In): ThreadReference? =
    input.optId()?.let { ThreadReference(ThreadId(it), input.optId()?.let(::EnvironmentId), input.opt()) }

  fun lineage(out: Out, lineage: Lineage) {
    out.optId(lineage.parent?.value)
    out.id(lineage.root.value)
    out.code(StoredCodes.lineageKind, lineage.kind)
  }

  fun lineage(input: In): Lineage = Lineage(input.optId()?.let(::ThreadId), ThreadId(input.id()), input.code(StoredCodes.lineageKind))

  fun settledOverride(out: Out, value: SettledOverride?) {
    out.bool(value != null)
    if (value != null) out.code(StoredCodes.settledOverride, value)
  }

  fun settledOverride(input: In): SettledOverride? = if (input.bool()) input.code(StoredCodes.settledOverride) else null

  private fun run(out: Out, run: Run) {
    out.id(run.id.value)
    out.long(run.ordinal)
    out.code(StoredCodes.runStatus, run.status)
    out.id(run.userMessageId.value)
    out.id(run.providerInstanceId)
    out.time(run.requestedAt)
    out.time(run.startedAt)
    out.time(run.completedAt)
    out.int(run.queuePosition)
    out.bool(run.queueHeld)
    out.bool(run.preparesWorktree)
    out.optId(run.queuedModel)
    out.optId(run.activeAttemptId)
  }

  private fun run(input: In): Run =
    Run(RunId(input.id()), input.long(), input.code(StoredCodes.runStatus), MessageId(input.id()), input.id(), input.time(), input.time(), input.time(), input.int(), input.bool(), input.bool(), input.optId(), input.optId())

  private fun attachment(out: Out, attachment: Attachment) {
    out.str(attachment.id)
    out.str(attachment.name)
    out.str(attachment.mimeType)
    out.bool(attachment.isImage)
    out.long(attachment.sizeBytes)
  }

  private fun attachment(input: In): Attachment = Attachment(input.str(), input.str(), input.str(), input.bool(), input.long())

  private fun message(out: Out, message: Message) {
    out.id(message.id.value)
    out.optId(message.runId?.value)
    out.code(StoredCodes.messageRole, message.role)
    out.str(message.textString())
    out.bool(message.complete)
    out.list(message.attachments) { attachment(out, it) }
    out.time(message.createdAt)
    out.time(message.updatedAt)
    out.bool(message.automatic)
    out.bool(message.followsThreadModel)
    val origin = message.origin
    out.bool(origin != null)
    if (origin == null) return
    out.id(origin.createdBy)
    out.id(origin.creationSource)
    sender(out, origin.sender)
  }

  private fun message(input: In): Message {
    val id = MessageId(input.id())
    val run = input.optId()?.let(::RunId)
    val role = input.code(StoredCodes.messageRole)
    val text = input.str()
    val complete = input.bool()
    val attachments = input.list { attachment(input) }
    val createdAt = input.time()
    val updatedAt = input.time()
    val automatic = input.bool()
    val followsThreadModel = input.bool()
    val origin = if (input.bool()) MessageOrigin.of(MessageRole.User, input.id(), input.id(), sender(input)) else null
    return Message(id, run, role, text, complete, attachments, createdAt, updatedAt, origin, automatic, followsThreadModel)
  }

  fun shown(out: Out, shown: RequestShown) {
    request(out, shown.request)
    when (val card = shown.card) {
      null -> out.int(NO_CARD)
      is ShownCard.Approval -> {
        out.int(APPROVAL_CARD)
        out.code(StoredCodes.requestKind, card.kind)
        out.opt(card.prompt)
        out.opt(card.reason)
        out.opt(card.appName)
        approvalOptions(out, card.options)
        approvalContext(out, card.pushHooks, card.fullAccessOverride)
      }
      is ShownCard.Input -> {
        val bounded = card.questions.any { it.maxSelections != null }
        out.int(if (bounded) BOUNDED_INPUT_CARD else INPUT_CARD)
        out.list(card.questions) { question(out, it, bounded) }
        out.bool(card.messageResponseMode)
        out.opt(card.answer?.text)
      }
    }
  }

  fun shown(input: In): RequestShown {
    val request = request(input)
    val card =
      when (val code = input.int()) {
        NO_CARD -> null
        APPROVAL_CARD -> ShownCard.Approval(input.code(StoredCodes.requestKind), input.opt(), input.opt(), input.opt(), approvalOptions(input), pushHooks(input), fullAccessOverride(input))
        INPUT_CARD, BOUNDED_INPUT_CARD -> ShownCard.Input(input.list { question(input, code == BOUNDED_INPUT_CARD) }, input.bool(), input.opt()?.let(::RawJson))
        else -> throw BlobFormatException("unknown card $code")
      }
    return RequestShown(request, card)
  }

  private fun sender(out: Out, sender: MessageSender?) {
    out.bool(sender != null)
    if (sender == null) return
    out.optId(sender.thread?.value)
    val linked = sender.linked
    out.bool(linked != null)
    if (linked != null) {
      out.id(linked.environmentId.value)
      out.id(linked.threadId.value)
      out.str(linked.title)
    }
    out.optId(sender.scheduledTaskId)
    val guest = sender.guest
    out.bool(guest != null)
    if (guest != null) {
      out.str(guest.name)
      out.str(guest.text)
    }
  }

  private fun sender(input: In): MessageSender? {
    if (!input.bool()) return null
    val thread = input.optId()?.let(::ThreadId)
    val linked = if (input.bool()) LinkedSender(EnvironmentId(input.id()), ThreadId(input.id()), input.str()) else null
    val task = input.optId()
    val guest = if (input.bool()) GuestAuthor(input.str(), input.str()) else null
    return MessageSender(thread, linked, task, guest)
  }

  private fun approvalContext(out: Out, hooks: PushHooks?, override: FullAccessOverride?) {
    out.bool(hooks != null)
    if (hooks != null) {
      out.str(hooks.branch)
      out.list(hooks.files) { out.str(it) }
      out.list(hooks.commands) {
        out.str(it.name)
        out.str(it.command)
      }
    }
    out.bool(override != null)
    if (override != null) out.code(StoredCodes.fullAccessOverride, override)
  }

  private fun pushHooks(input: In): PushHooks? =
    if (!input.bool()) null else PushHooks(input.str(), input.list { input.str() }, input.list { PushHookCommand(input.str(), input.str()) })

  private fun fullAccessOverride(input: In): FullAccessOverride? = if (input.bool()) input.code(StoredCodes.fullAccessOverride) else null

  private fun approvalOptions(out: Out, options: List<ApprovalOption>?) {
    out.bool(options != null)
    if (options != null) {
      out.list(options) {
        out.str(it.decision)
        out.opt(it.label)
        out.opt(it.warning)
        out.bool(it.projectScope)
      }
    }
  }

  private fun approvalOptions(input: In): List<ApprovalOption>? = if (input.bool()) input.list { ApprovalOption(input.str(), input.opt(), input.opt(), input.bool()) } else null

  private fun request(out: Out, request: RuntimeRequest) {
    out.id(request.id.value)
    out.code(StoredCodes.requestKind, request.kind)
    out.code(StoredCodes.requestStatus, request.status)
    out.int(
      when (val capability = request.capability) {
        is ResponseCapability.Live -> if (capability.supportsFeedback) LIVE_WITH_FEEDBACK else LIVE
        ResponseCapability.Message -> BY_MESSAGE
        ResponseCapability.NotResumable -> NOT_RESUMABLE
        ResponseCapability.Unknown -> UNKNOWN_CAPABILITY
      }
    )
    out.optId(request.providerTurnId)
    out.time(request.createdAt)
  }

  private fun request(input: In): RuntimeRequest =
    RuntimeRequest(
      RuntimeRequestId(input.id()),
      input.code(StoredCodes.requestKind),
      input.code(StoredCodes.requestStatus),
      when (val code = input.int()) {
        LIVE -> ResponseCapability.Live(false)
        LIVE_WITH_FEEDBACK -> ResponseCapability.Live(true)
        BY_MESSAGE -> ResponseCapability.Message
        NOT_RESUMABLE -> ResponseCapability.NotResumable
        UNKNOWN_CAPABILITY -> ResponseCapability.Unknown
        else -> throw BlobFormatException("unknown capability $code")
      },
      input.optId(),
      input.time(),
    )

  private fun attempt(out: Out, attempt: Attempt) {
    out.id(attempt.id)
    out.id(attempt.runId.value)
    out.optId(attempt.rootNodeId)
    out.code(StoredCodes.attemptStatus, attempt.status)
  }

  private fun attempt(input: In): Attempt = Attempt(input.id(), RunId(input.id()), input.optId(), input.code(StoredCodes.attemptStatus))

  private fun subagent(out: Out, subagent: Subagent) {
    out.id(subagent.id)
    out.opt(subagent.title)
    out.code(StoredCodes.itemStatus, subagent.status)
    out.optId(subagent.childThreadId?.value)
    out.str(subagent.prompt)
    out.detail(subagent.promptDetail)
    out.opt(subagent.result)
    out.detail(subagent.resultDetail)
  }

  private fun subagent(input: In): Subagent =
    Subagent(input.id(), input.opt(), input.code(StoredCodes.itemStatus), input.optId()?.let(::ThreadId), input.str(), input.detail(), input.opt(), input.detail())

  private fun plan(out: Out, plan: Plan) {
    out.id(plan.id)
    out.code(StoredCodes.planKind, plan.kind)
    out.code(StoredCodes.planStatus, plan.status)
    out.text(plan.markdown)
  }

  private fun plan(input: In): Plan = Plan(input.id(), input.code(StoredCodes.planKind), input.code(StoredCodes.planStatus), input.text())

  private fun files(out: Out, files: List<CheckpointFile>) =
    out.list(files) {
      out.str(it.path)
      out.str(it.kind)
      out.int(it.additions)
      out.int(it.deletions)
    }

  private fun files(input: In): List<CheckpointFile> = input.list { CheckpointFile(input.str(), input.str(), input.int(), input.int()) }

  private fun totals(out: Out, total: FileTotals?) {
    out.bool(total != null)
    if (total != null) {
      out.int(total.count)
      out.int(total.additions)
      out.int(total.deletions)
    }
  }

  private fun totals(input: In): FileTotals? = if (input.bool()) FileTotals(input.int(), input.int(), input.int()) else null

  private fun checkpoint(out: Out, checkpoint: Checkpoint) {
    out.id(checkpoint.id)
    files(out, checkpoint.files)
    totals(out, checkpoint.total)
  }

  private fun checkpoint(input: In): Checkpoint = Checkpoint(input.id(), files(input), totals(input))

  private fun header(out: Out, header: ItemHeader) {
    out.id(header.id.value)
    out.optId(header.runId?.value)
    out.optId(header.nodeId)
    out.optId(header.providerTurnId)
    out.optId(header.parentItemId?.value)
    out.long(header.ordinal)
    out.code(StoredCodes.itemStatus, header.status)
    out.opt(header.title)
    out.time(header.startedAt)
    out.time(header.updatedAt)
    out.time(header.completedAt)
    out.bool(header.declined)
    out.bool(header.awaitingApproval)
    val deferred = header.deferred
    out.bool(deferred != null)
    if (deferred != null) {
      out.str(deferred.cursor)
      out.int(deferred.itemCount)
      out.long(deferred.lastOrdinal)
      out.bool(deferred.deferredTurn)
    }
  }

  private fun header(input: In): ItemHeader =
    ItemHeader(
      id = ItemId(input.id()),
      runId = input.optId()?.let(::RunId),
      nodeId = input.optId(),
      providerTurnId = input.optId(),
      parentItemId = input.optId()?.let(::ItemId),
      ordinal = input.long(),
      status = input.code(StoredCodes.itemStatus),
      title = input.opt(),
      startedAt = input.time(),
      updatedAt = input.time(),
      completedAt = input.time(),
      declined = input.bool(),
      awaitingApproval = input.bool(),
      deferred = if (input.bool()) DeferredWork(input.str(), input.int(), input.long(), input.bool(), LoadState.Idle) else null,
    )

  private fun item(out: Out, item: TurnItem, messages: dev.deepu.fast.core.domain.RecordMap<Message>) {
    when (item) {
      is TurnItem.Notification -> {
        begin(out, NOTIFICATION, item)
        out.opt(item.sourceKind)
        out.str(item.outcome)
        out.str(item.summary)
        out.opt(item.detail)
        out.bool(item.detailTruncated)
      }
      is TurnItem.UserMessage -> {
        begin(out, USER_MESSAGE, item)
        out.id(item.messageId.value)
        val shared = messages[item.messageId.value]?.textMatchesString(item.text) == true
        out.bool(shared)
        if (!shared) out.str(item.text)
        out.list(item.attachments) { attachment(out, it) }
        out.code(StoredCodes.inputIntent, item.inputIntent)
        out.id(item.createdBy)
        out.id(item.creationSource)
        out.bool(item.freshContext)
        out.opt(item.modelSwitchTo)
        sender(out, item.sender)
      }
      is TurnItem.AssistantMessage -> {
        begin(out, ASSISTANT_MESSAGE, item)
        out.id(item.messageId.value)
        val shared = messages[item.messageId.value]?.textMatchesChunks(item.text) == true
        out.bool(shared)
        if (!shared) out.text(item.text)
        out.bool(item.streaming)
        val phase = item.phase
        out.bool(phase != null)
        if (phase != null) out.code(StoredCodes.assistantPhase, phase)
        out.bool(item.asyncDelivery)
        out.int(item.attachmentCount)
      }
      is TurnItem.Reasoning -> {
        begin(out, REASONING, item)
        out.text(item.text)
        out.bool(item.streaming)
        out.detail(item.detail)
      }
      is TurnItem.ProposedPlan -> {
        begin(out, PROPOSED_PLAN, item)
        out.id(item.planId)
        out.text(item.markdown)
        out.bool(item.streaming)
      }
      is TurnItem.TodoList -> {
        begin(out, TODO_LIST, item)
        out.id(item.planId)
        out.list(item.steps) {
          out.str(it.text)
          out.code(StoredCodes.todoStepStatus, it.status)
        }
      }
      is TurnItem.UserInputRequest -> {
        begin(out, USER_INPUT_REQUEST, item)
        out.id(item.requestId.value)
        out.list(item.questions) { question(out, it) }
        out.bool(item.messageResponseMode)
        out.opt(item.answer?.text)
        reference(out, item.answeredBy)
      }
      is TurnItem.FileChange -> {
        begin(out, FILE_CHANGE, item)
        out.str(item.fileName)
        out.optInt(item.additions)
        out.optInt(item.deletions)
        out.list(item.paths) { out.str(it) }
        out.bool(item.action != null)
        item.action?.let { out.code(StoredCodes.fileAction, it) }
        out.detail(item.detail)
      }
      is TurnItem.CommandExecution -> {
        begin(out, COMMAND_EXECUTION, item)
        out.str(item.input)
        out.opt(item.description)
        out.optInt(item.exitCode)
        out.bool(item.outputIndicatesFailure)
        out.opt(item.savedOutputPath)
        out.bool(item.preview)
        out.detail(item.detail)
      }
      is TurnItem.FileSearch -> {
        begin(out, FILE_SEARCH, item)
        out.opt(item.pattern)
      }
      is TurnItem.WebSearch -> {
        begin(out, WEB_SEARCH, item)
        out.list(item.patterns) { out.str(it) }
      }
      is TurnItem.ApprovalRequest -> {
        begin(out, APPROVAL_REQUEST, item)
        out.id(item.requestId.value)
        out.code(StoredCodes.requestKind, item.requestKind)
        out.opt(item.prompt)
        out.opt(item.reason)
        out.opt(item.appName)
        approvalOptions(out, item.options)
        approvalContext(out, item.pushHooks, item.fullAccessOverride)
      }
      is TurnItem.Checkpoint -> {
        begin(out, CHECKPOINT, item)
        out.id(item.checkpointId)
        files(out, item.files)
        totals(out, item.total)
        out.detail(item.detail)
      }
      is TurnItem.RunInterruptRequest -> {
        begin(out, RUN_INTERRUPT_REQUEST, item)
        out.str(item.message)
        out.time(item.unresponsiveAt)
        reference(out, item.stoppedBy)
      }
      is TurnItem.RunInterruptResult -> {
        begin(out, RUN_INTERRUPT_RESULT, item)
        out.str(item.message)
      }
      is TurnItem.SystemNotice -> {
        begin(out, SYSTEM_NOTICE, item)
        out.str(item.message)
        val level = item.level
        out.bool(level != null)
        if (level != null) out.code(StoredCodes.noticeLevel, level)
        out.bool(item.mcpSignIn != null)
        item.mcpSignIn?.let {
          out.id(it.threadId.value)
          out.optId(it.providerThreadId)
          out.str(it.server)
          out.bool(it.requested)
        }
      }
      is TurnItem.Error -> {
        begin(out, ERROR, item)
        out.str(item.failureClass)
        out.str(item.message)
        out.opt(item.code)
      }
      is TurnItem.Compaction -> {
        begin(out, COMPACTION, item)
        out.optLong(item.beforeTokens)
        out.optLong(item.afterTokens)
      }
      is TurnItem.Handoff -> {
        begin(out, HANDOFF, item)
        out.opt(item.summary)
      }
      is TurnItem.Fork -> {
        begin(out, FORK, item)
        out.id(item.targetThreadId.value)
      }
      is TurnItem.ThreadCreated -> {
        begin(out, THREAD_CREATED, item)
        out.id(item.targetThreadId.value)
      }
      is TurnItem.SecretRequest -> {
        begin(out, SECRET_REQUEST, item)
        out.str(item.label)
        out.str(item.reason)
        out.bool(item.request != null)
        item.request?.let { request ->
          out.id(request.threadId.value)
          out.code(StoredCodes.secretStatus, request.status)
          out.code(StoredCodes.visibility, request.visibility)
          out.bool(request.file)
          out.opt(request.url)
          out.opt(request.placeholder)
          out.bool(request.fields != null)
          request.fields?.let { fields ->
            out.list(fields) {
              out.str(it.name)
              out.str(it.label)
              out.opt(it.placeholder)
              out.bool(it.secret)
              out.bool(it.optional)
            }
          }
        }
      }
      is TurnItem.LinkRequest -> {
        begin(out, LINK_REQUEST, item)
        out.str(item.reason)
        out.opt(item.linkStatus)
        out.optId(item.pending?.threadId?.value)
        item.pending?.let {
          out.optId(it.environmentId?.value)
          out.opt(it.requestedAccess)
          out.opt(it.hint)
        }
      }
      is TurnItem.FeedbackRequest -> {
        begin(out, FEEDBACK_REQUEST, item)
        out.str(item.subject)
      }
      is TurnItem.HandoffRequest -> {
        begin(out, HANDOFF_REQUEST, item)
        out.opt(item.label)
      }
      is TurnItem.Subagent -> {
        begin(out, SUBAGENT, item)
        out.id(item.subagentId)
        out.id(item.origin)
        out.id(item.providerInstanceId)
        out.optId(item.childThreadId?.value)
        out.str(item.prompt)
        out.detail(item.promptDetail)
        out.opt(item.progress)
        out.opt(item.result)
        out.detail(item.resultDetail)
        out.optId(item.nativeId)
      }
      is TurnItem.DynamicTool -> {
        begin(out, DYNAMIC_TOOL, item)
        out.optId(item.toolName)
        out.opt(item.input?.text)
        out.bool(item.outputExpired)
        out.detail(item.detail)
      }
      is TurnItem.Unknown -> {
        begin(out, UNKNOWN, item)
        out.id(item.type)
      }
    }
  }

  private fun begin(out: Out, kind: Int, item: TurnItem) {
    out.int(kind)
    header(out, item.header)
  }

  private fun item(input: In, messages: dev.deepu.fast.core.domain.RecordMap<Message>): TurnItem {
    val kind = input.int()
    val header = header(input)
    return when (kind) {
      NOTIFICATION -> TurnItem.Notification(header, input.opt(), input.str(), input.str(), input.opt(), input.bool())
      USER_MESSAGE -> {
        val messageId = MessageId(input.id())
        val shared = input.bool()
        val text =
          if (shared) {
            val msg = messages[messageId.value] ?: throw BlobFormatException("missing shared user message ${messageId.value}")
            msg.rawString() ?: msg.textString()
          } else {
            input.str()
          }
        TurnItem.UserMessage(
          header,
          messageId,
          text,
          input.list { attachment(input) },
          input.code(StoredCodes.inputIntent),
          input.id(),
          input.id(),
          input.bool(),
          input.opt(),
          sender(input),
        )
      }
      ASSISTANT_MESSAGE -> {
        val messageId = MessageId(input.id())
        val shared = input.bool()
        val text =
          if (shared) {
            val msg = messages[messageId.value] ?: throw BlobFormatException("missing shared assistant message ${messageId.value}")
            msg.text
          } else {
            input.text()
          }
        TurnItem.AssistantMessage(
          header,
          messageId,
          text,
          input.bool(),
          if (input.bool()) input.code(StoredCodes.assistantPhase) else null,
          input.bool(),
          input.int(),
        )
      }
      REASONING -> TurnItem.Reasoning(header, input.text(), input.bool(), input.detail())
      PROPOSED_PLAN -> TurnItem.ProposedPlan(header, input.id(), input.text(), input.bool())
      TODO_LIST -> TurnItem.TodoList(header, input.id(), input.list { TodoStep(input.str(), input.code(StoredCodes.todoStepStatus)) })
      USER_INPUT_REQUEST -> TurnItem.UserInputRequest(header, RuntimeRequestId(input.id()), input.list { question(input) }, input.bool(), input.opt()?.let(::RawJson), reference(input))
      FILE_CHANGE -> TurnItem.FileChange(header, input.str(), input.optInt(), input.optInt(), input.list { input.str() }, if (input.bool()) input.code(StoredCodes.fileAction) else null, input.detail())
      COMMAND_EXECUTION -> TurnItem.CommandExecution(header, input.str(), input.opt(), input.optInt(), input.bool(), savedOutputPath = input.opt(), preview = input.bool(), detail = input.detail())
      FILE_SEARCH -> TurnItem.FileSearch(header, input.opt())
      WEB_SEARCH -> TurnItem.WebSearch(header, input.list { input.str() })
      APPROVAL_REQUEST ->
        TurnItem.ApprovalRequest(
          header,
          RuntimeRequestId(input.id()),
          input.code(StoredCodes.requestKind),
          input.opt(),
          input.opt(),
          input.opt(),
          approvalOptions(input),
          pushHooks(input),
          fullAccessOverride(input),
        )
      CHECKPOINT -> TurnItem.Checkpoint(header, input.id(), files(input), totals(input), input.detail())
      RUN_INTERRUPT_REQUEST -> TurnItem.RunInterruptRequest(header, input.str(), input.time(), reference(input))
      RUN_INTERRUPT_RESULT -> TurnItem.RunInterruptResult(header, input.str())
      SYSTEM_NOTICE -> TurnItem.SystemNotice(
        header, input.str(), if (input.bool()) input.code(StoredCodes.noticeLevel) else null,
        if (input.bool()) McpSignIn(ThreadId(input.id()), input.optId(), input.str(), input.bool()) else null,
      )
      ERROR -> TurnItem.Error(header, input.str(), input.str(), input.opt())
      COMPACTION -> TurnItem.Compaction(header, input.optLong(), input.optLong())
      HANDOFF -> TurnItem.Handoff(header, input.opt())
      FORK -> TurnItem.Fork(header, ThreadId(input.id()))
      THREAD_CREATED -> TurnItem.ThreadCreated(header, ThreadId(input.id()))
      SECRET_REQUEST -> {
        val label = input.str()
        val reason = input.str()
        val request = if (!input.bool()) null else SecretRequest(
          ThreadId(input.id()), header.id, label.trim(), reason, input.code(StoredCodes.secretStatus),
          input.code(StoredCodes.visibility), input.bool(), input.opt(), input.opt(),
          if (!input.bool()) null else input.list { SecretField(input.str(), input.str(), input.opt(), input.bool(), input.bool()) },
        )
        TurnItem.SecretRequest(header, label, reason, request)
      }
      LINK_REQUEST -> {
        val reason = input.str()
        val linkStatus = input.opt()
        TurnItem.LinkRequest(header, reason, input.optId()?.let {
          PeerRequest(ThreadId(it), header.id, reason, input.optId()?.let(::EnvironmentId), input.opt(), input.opt())
        }, linkStatus)
      }
      FEEDBACK_REQUEST -> TurnItem.FeedbackRequest(header, input.str())
      HANDOFF_REQUEST -> TurnItem.HandoffRequest(header, input.opt())
      SUBAGENT ->
        TurnItem.Subagent(
          header,
          input.id(),
          input.id(),
          input.id(),
          input.optId()?.let(::ThreadId),
          input.str(),
          input.detail(),
          input.opt(),
          input.opt(),
          input.detail(),
          input.optId(),
        )
      DYNAMIC_TOOL -> TurnItem.DynamicTool(header, input.optId(), input.opt()?.let(::RawJson), outputExpired = input.bool(), detail = input.detail())
      UNKNOWN -> TurnItem.Unknown(header, input.id())
      else -> throw BlobFormatException("unknown item kind $kind")
    }
  }

  private fun question(out: Out, question: Question, bounded: Boolean = true) {
    out.str(question.id)
    out.opt(question.header)
    out.str(question.question)
    out.list(question.options) {
      out.str(it.label)
      out.opt(it.description)
      out.opt(it.value)
    }
    out.bool(question.multiSelect)
    out.int(question.minSelections)
    val required = question.required
    out.bool(required != null)
    if (required != null) out.bool(required)
    out.bool(question.allowCustomAnswer)
    out.opt(question.initialAnswer)
    if (bounded) out.optInt(question.maxSelections)
  }

  private fun question(input: In, bounded: Boolean = true): Question =
    Question(
      input.str(),
      input.opt(),
      input.str(),
      input.list { QuestionOption(input.str(), input.opt(), input.opt()) },
      input.bool(),
      input.int(),
      if (input.bool()) input.bool() else null,
      input.bool(),
      input.opt(),
      if (bounded) input.optInt() else null,
    )

  private const val BOUNDED_INPUT_CARD = 3
  private const val NO_CARD = 0
  private const val APPROVAL_CARD = 1
  private const val INPUT_CARD = 2
  private const val LIVE = 0
  private const val LIVE_WITH_FEEDBACK = 1
  private const val BY_MESSAGE = 2
  private const val NOT_RESUMABLE = 3
  private const val UNKNOWN_CAPABILITY = 4

  private const val NOTIFICATION = 0
  private const val USER_MESSAGE = 1
  private const val ASSISTANT_MESSAGE = 2
  private const val REASONING = 3
  private const val PROPOSED_PLAN = 4
  private const val TODO_LIST = 5
  private const val USER_INPUT_REQUEST = 6
  private const val FILE_CHANGE = 7
  private const val COMMAND_EXECUTION = 8
  private const val FILE_SEARCH = 9
  private const val WEB_SEARCH = 10
  private const val APPROVAL_REQUEST = 11
  private const val CHECKPOINT = 12
  private const val RUN_INTERRUPT_REQUEST = 13
  private const val RUN_INTERRUPT_RESULT = 14
  private const val SYSTEM_NOTICE = 15
  private const val ERROR = 16
  private const val COMPACTION = 17
  private const val HANDOFF = 18
  private const val FORK = 19
  private const val THREAD_CREATED = 20
  private const val SECRET_REQUEST = 21
  private const val LINK_REQUEST = 22
  private const val FEEDBACK_REQUEST = 23
  private const val HANDOFF_REQUEST = 24
  private const val SUBAGENT = 25
  private const val DYNAMIC_TOOL = 26
  private const val UNKNOWN = 27
}
