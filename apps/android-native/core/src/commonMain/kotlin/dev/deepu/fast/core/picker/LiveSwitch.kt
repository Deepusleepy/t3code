package dev.deepu.fast.core.picker

import dev.deepu.fast.core.ThreadRef
import dev.deepu.fast.core.domain.RuntimeMode
import dev.deepu.fast.core.domain.Seq
import dev.deepu.fast.core.domain.ToolResult
import dev.deepu.fast.core.engine.SessionIdentity
import dev.deepu.fast.core.newthread.ModelPick
import dev.deepu.fast.core.present.ThreadModel
import dev.deepu.fast.core.runtime.HostTools
import dev.deepu.fast.core.runtime.T3Core
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.withTimeoutOrNull

data class RunSettings(val model: ModelPick?, val runtime: RuntimeMode)

fun ThreadModel.settings() = RunSettings(header.selection?.pick(), header.runtime ?: RuntimeMode.Unknown)

enum class SwitchIssue { Busy, Changed, Denied, Unsupported, Refused, Disconnected, Unconfirmed }

data class SwitchResult(val issue: SwitchIssue? = null, val modelApplied: Boolean = false)

private class Pending(val session: SessionIdentity, val target: RunSettings, val receipt: Seq? = null, val waiting: Boolean = false)

private val changes = MutableStateFlow<Map<ThreadRef, Pending>>(emptyMap())

fun switching(ref: ThreadRef): Flow<Boolean> = changes.map { ref in it }.distinctUntilChanged()

fun switchingNow(ref: ThreadRef) = ref in changes.value

private fun finish(ref: ThreadRef, pending: Pending) {
  changes.update { if (it[ref] === pending) it - ref else it }
}

private fun T3Core.confirmed(ref: ThreadRef, model: ThreadModel, expected: Pending): SwitchIssue? {
  val shell = shell(ref.environmentId)?.value ?: return SwitchIssue.Disconnected
  if (shell.confirmedSession !== expected.session || model.confirmedSession !== expected.session) return SwitchIssue.Disconnected
  val state = shell.state ?: return SwitchIssue.Disconnected
  val row = state.threads[ref.threadId.value]
  if (row != null) {
    if (expected.receipt != null && state.cursor < expected.receipt) return SwitchIssue.Unconfirmed
    val selection = row.model?.let { ModelPick(row.selectionInstanceId ?: row.providerInstanceId.orEmpty(), it, row.options) }
    if (RunSettings(selection, row.runtimeMode) != expected.target) return if (expected.receipt == null) SwitchIssue.Unconfirmed else SwitchIssue.Changed
  }
  return if (model.settings() == expected.target) null else SwitchIssue.Unconfirmed
}

suspend fun T3Core.watchSwitch(ref: ThreadRef, models: StateFlow<ThreadModel>) {
  val shell = shell(ref.environmentId) ?: return
  combine(changes, models, shell) { all, model, view ->
    val pending = all[ref]?.takeIf { it.waiting } ?: return@combine
    if (view.confirmedSession != null && model.confirmedSession === view.confirmedSession &&
      (pending.session !== view.confirmedSession || confirmed(ref, model, pending) != SwitchIssue.Unconfirmed)) finish(ref, pending)
  }.collect()
}

suspend fun T3Core.switchModel(
  tools: HostTools,
  ref: ThreadRef,
  models: StateFlow<ThreadModel>,
  cwd: String,
  shown: RunSettings,
  target: RunSettings,
): SwitchResult {
  val session = tools.identity ?: return SwitchResult(SwitchIssue.Disconnected)
  val shell = shell(ref.environmentId) ?: return SwitchResult(SwitchIssue.Disconnected)
  fun ready() = tools.environment == ref.environmentId && shell.value.confirmedSession === session &&
    models.value.confirmedSession === session && tools.workspace(ref.threadId)?.root == cwd

  val start = Pending(session, shown)
  while (true) {
    val held = changes.value
    if (ref in held) return SwitchResult(SwitchIssue.Busy)
    if (changes.compareAndSet(held, held + (ref to start))) break
  }
  var applied = false
  var uncertain: Pending? = null
  suspend fun change(before: RunSettings, after: RunSettings, write: suspend () -> ToolResult<Seq>): SwitchIssue? {
    if (!ready()) return SwitchIssue.Disconnected
    if (confirmed(ref, models.value, Pending(session, before)) != null) return SwitchIssue.Changed
    uncertain = Pending(session, after, waiting = true)
    val answer = write()
    val receipt = when (answer) {
      is ToolResult.Ok -> answer.value
      ToolResult.Denied -> return SwitchIssue.Denied.also { uncertain = null }
      ToolResult.Unsupported -> return SwitchIssue.Unsupported.also { uncertain = null }
      is ToolResult.Refused -> return SwitchIssue.Refused.also { uncertain = null }
      ToolResult.Stale, ToolResult.Disconnected -> return SwitchIssue.Disconnected
      ToolResult.Malformed, ToolResult.Unconfirmed -> null
    }
    val pending = Pending(session, after, receipt, waiting = true)
    uncertain = pending
    val result = withTimeoutOrNull(5_000) {
      combine(models, shell) { model, _ -> confirmed(ref, model, pending) }
        .first { it != SwitchIssue.Unconfirmed }.let { SwitchResult(it) }
    } ?: return SwitchIssue.Unconfirmed
    if (result.issue != SwitchIssue.Disconnected) uncertain = null
    return result.issue
  }
  try {
    val pick = target.model ?: return SwitchResult(SwitchIssue.Changed)
    val intermediate = shown.copy(model = pick)
    if (shown.model != pick) {
      if (shown.model?.instanceId != pick.instanceId && models.value.stop?.leftBehind == false) return SwitchResult(SwitchIssue.Busy)
      change(shown, intermediate) { tools.setModel(ref.threadId, pick.selection()) }?.let { return SwitchResult(it) }
      applied = true
    }
    if (shown.runtime != target.runtime) {
      change(intermediate, target) { tools.setRuntime(ref.threadId, target.runtime) }?.let { return SwitchResult(it, applied) }
    }
    return SwitchResult(modelApplied = applied)
  } finally {
    val pending = uncertain
    if (pending == null) finish(ref, start)
    else changes.update { it + (ref to pending) }
  }
}
