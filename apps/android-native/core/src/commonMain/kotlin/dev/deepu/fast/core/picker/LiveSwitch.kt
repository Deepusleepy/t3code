package dev.deepu.fast.core.picker

import dev.deepu.fast.core.ThreadRef
import dev.deepu.fast.core.domain.RuntimeMode
import dev.deepu.fast.core.domain.Seq
import dev.deepu.fast.core.domain.ToolResult
import dev.deepu.fast.core.engine.SessionIdentity
import dev.deepu.fast.core.newthread.ModelPick
import dev.deepu.fast.core.present.ThreadModel
import dev.deepu.fast.core.present.ThreadStatus
import dev.deepu.fast.core.runtime.ThreadHandle
import dev.deepu.fast.core.runtime.HostTools
import dev.deepu.fast.core.runtime.T3Core
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.withTimeoutOrNull

data class RunSettings(val model: ModelPick?, val runtime: RuntimeMode)

fun ThreadModel.settings() = RunSettings(header.selection?.pick(), header.runtime ?: RuntimeMode.Unknown)

enum class SwitchIssue { Busy, Outgoing, Changed, Denied, Unsupported, Refused, Disconnected, Unconfirmed }

data class SwitchResult(val issue: SwitchIssue? = null, val modelApplied: Boolean = false)

private sealed interface Gate
private class Reservations(val count: Int) : Gate
private class Pending(
  val session: SessionIdentity,
  val target: RunSettings,
  val receipt: Seq? = null,
  val before: RunSettings? = null,
) : Gate

private val changes = MutableStateFlow<Map<ThreadRef, Gate>>(emptyMap())

fun switching(ref: ThreadRef): Flow<Boolean> = changes.map { it[ref] is Pending }.distinctUntilChanged()

fun switchingNow(ref: ThreadRef) = changes.value[ref] is Pending

internal fun reserveTurn(ref: ThreadRef, reserve: () -> Boolean): Boolean {
  changes.update { held ->
    val active = held[ref]
    if (active is Pending) return false
    held + (ref to Reservations(((active as? Reservations)?.count ?: 0) + 1))
  }
  return try {
    reserve()
  } finally {
    changes.update { held ->
      val count = (held[ref] as Reservations).count
      if (count == 1) held - ref else held + (ref to Reservations(count - 1))
    }
  }
}

private fun finish(ref: ThreadRef, pending: Pending) {
  changes.update { if (it[ref] === pending) it - ref else it }
}

private fun ThreadModel.terminal() = status == ThreadStatus.Deleted || status == ThreadStatus.Forbidden || status == ThreadStatus.Unpaired

private fun T3Core.confirmed(ref: ThreadRef, model: ThreadModel, expected: Pending): SwitchIssue? {
  val shell = shell(ref.environmentId)?.value ?: return SwitchIssue.Disconnected
  val session = shell.confirmedSession ?: return SwitchIssue.Disconnected
  if (model.terminal()) return SwitchIssue.Disconnected
  if (model.confirmedSession !== session) return SwitchIssue.Unconfirmed
  val state = shell.state ?: return SwitchIssue.Disconnected
  val row = state.threads[ref.threadId.value]
  val detail = model.settings()
  if (row != null) {
    if (session === expected.session && expected.receipt != null && state.cursor < expected.receipt) return SwitchIssue.Unconfirmed
    val selection = row.model?.let { ModelPick(row.selectionInstanceId ?: row.providerInstanceId.orEmpty(), it, row.options) }
    if (RunSettings(selection, row.runtimeMode) != detail) return SwitchIssue.Unconfirmed
  }
  if (session !== expected.session) return SwitchIssue.Changed
  if (detail == expected.target) return null
  if (expected.before != null && (row == null || expected.receipt == null && detail == expected.before)) return SwitchIssue.Unconfirmed
  return SwitchIssue.Changed
}

suspend fun T3Core.watchSwitch(ref: ThreadRef, models: StateFlow<ThreadModel>) {
  val views = shell(ref.environmentId)
  combine(changes, models, views ?: flowOf(null), environments) { all, model, _, _ ->
    val pending = all[ref] as? Pending ?: return@combine
    if (model.terminal() || shell(ref.environmentId) == null) finish(ref, pending)
    else if (pending.before != null && confirmed(ref, model, pending).let { it == null || it == SwitchIssue.Changed }) finish(ref, pending)
  }.collect()
}

suspend fun T3Core.switchModel(
  tools: HostTools,
  handle: ThreadHandle,
  cwd: String,
  shown: RunSettings,
  target: RunSettings,
): SwitchResult {
  val ref = handle.ref
  val models = handle.model
  val session = tools.identity ?: return SwitchResult(SwitchIssue.Disconnected)
  val shell = shell(ref.environmentId) ?: return SwitchResult(SwitchIssue.Disconnected)
  fun ready() = tools.environment == ref.environmentId && shell.value.confirmedSession === session &&
    models.value.confirmedSession === session && tools.workspace(ref.threadId)?.root == cwd

  val start = Pending(session, shown)
  while (true) {
    val held = changes.value
    if (ref in held) return SwitchResult(if (held[ref] is Reservations) SwitchIssue.Outgoing else SwitchIssue.Busy)
    if (changes.compareAndSet(held, held + (ref to start))) break
  }
  var applied = false
  var uncertain: Pending? = null
  suspend fun change(before: RunSettings, after: RunSettings, write: suspend (() -> Boolean) -> ToolResult<Seq>): SwitchIssue? {
    if (!ready()) return SwitchIssue.Disconnected
    val prior = Pending(session, before)
    fun conflict(): SwitchIssue? {
      val check = confirmed(ref, models.value, prior) ?: return null
      if (check == SwitchIssue.Unconfirmed) uncertain = Pending(session, before, Seq.None, before)
      return SwitchIssue.Changed
    }
    conflict()?.let { return it }
    uncertain = Pending(session, after, before = before)
    val answer = write { confirmed(ref, models.value, prior) == null }
    val receipt = when (answer) {
      is ToolResult.Ok -> answer.value
      ToolResult.Denied -> {
        uncertain = null
        return conflict() ?: SwitchIssue.Denied
      }
      ToolResult.Unsupported -> return SwitchIssue.Unsupported.also { uncertain = null }
      is ToolResult.Refused -> return SwitchIssue.Refused.also { uncertain = null }
      ToolResult.Stale, ToolResult.Disconnected -> return SwitchIssue.Disconnected
      ToolResult.Malformed, ToolResult.Unconfirmed -> null
    }
    val pending = Pending(session, after, receipt, before)
    uncertain = pending
    val result = withTimeoutOrNull(5_000) {
      combine(models, shell) { model, _ -> confirmed(ref, model, pending) }
        .first { it != SwitchIssue.Unconfirmed }.let { SwitchResult(it) }
    } ?: return SwitchIssue.Unconfirmed
    if (result.issue != SwitchIssue.Disconnected) uncertain = null
    return result.issue
  }
  try {
    if (handle.hasOutgoingTurn) return SwitchResult(SwitchIssue.Outgoing)
    val pick = target.model ?: return SwitchResult(SwitchIssue.Changed)
    val intermediate = shown.copy(model = pick)
    if (shown.model != pick) {
      if (shown.model?.instanceId != pick.instanceId && models.value.stop?.leftBehind == false) return SwitchResult(SwitchIssue.Busy)
      change(shown, intermediate) { tools.setModel(ref.threadId, pick.selection()) }?.let { return SwitchResult(it) }
      applied = true
    }
    if (shown.runtime != target.runtime) {
      change(intermediate, target) { beforeSend -> tools.setRuntime(ref.threadId, target.runtime, beforeSend) }?.let { return SwitchResult(it, applied) }
    }
    return SwitchResult(modelApplied = applied)
  } finally {
    val pending = uncertain
    if (pending == null || models.value.terminal() || this.shell(ref.environmentId) == null) finish(ref, start)
    else changes.update { if (it[ref] === start) it + (ref to pending) else it }
  }
}
