package dev.deepu.fast.core.actions

import dev.deepu.fast.core.EnvironmentId
import dev.deepu.fast.core.ProjectId
import dev.deepu.fast.core.ThreadId
import dev.deepu.fast.core.domain.ShellStreamValue
import dev.deepu.fast.core.domain.ThreadSummary
import dev.deepu.fast.core.lane.HostPort
import dev.deepu.fast.core.lane.Outcome
import dev.deepu.fast.core.lane.Rpc
import dev.deepu.fast.core.lane.wire.ArchivedQuery
import dev.deepu.fast.core.present.RowEffect
import dev.deepu.fast.core.present.ThreadListPresenter
import dev.deepu.fast.core.present.ThreadListRow
import dev.deepu.fast.core.present.derive.msOrNull
import dev.deepu.fast.core.wire.JsonReader
import dev.deepu.fast.core.wire.ShellStreamCodec
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

/** One host's archived threads, read from the host when opened. Unarchive and Delete them with [dev.deepu.fast.core.runtime.T3Core.perform]. */
interface ArchivedHandle {
  val model: StateFlow<ArchivedModel>

  fun refresh()

  fun close()
}

/** Newest archived first. [message] is the host's words when [state] is Failed. */
data class ArchivedModel(val rows: List<ThreadListRow>, val state: ArchivedState, val message: String? = null)

enum class ArchivedState { Loading, Ready, Offline, Failed }

internal val archivedShell = Rpc("orchestration.getArchivedShellSnapshot", ArchivedQuery::write, ::readArchived)

private fun readArchived(r: JsonReader): ShellStreamValue.Snapshot {
  val start = r.pos
  r.skipValue()
  return ShellStreamCodec().decodeArchived(r.text, start, r.pos)
}

internal class LiveArchived(
  override val env: EnvironmentId,
  label: String?,
  private val port: HostPort,
  private val actions: ThreadActions,
  scope: CoroutineScope,
  private val nowMs: () -> Long,
  private val listedProject: (ProjectId) -> String?,
) : ArchivedHandle, ArchivedSink {
  /** [landed] is what the host accepted while a read was out, applied again over that read's answer, which may predate it. */
  private class Base(val threads: Map<String, ThreadSummary>, val projects: Map<String, String>, val state: ArchivedState, val message: String?, val landed: List<Pair<String, RowEffect>> = emptyList())

  private val job = SupervisorJob(scope.coroutineContext[Job])
  private val scope = CoroutineScope(scope.coroutineContext + job)
  private val presenter = ThreadListPresenter(env, label)
  private val base = MutableStateFlow(Base(emptyMap(), emptyMap(), ArchivedState.Loading, null))
  private var fetch: Job? = null

  override val model: StateFlow<ArchivedModel> =
    combine(base, actions.model) { base, actions -> present(base, actions) }.stateIn(this.scope, SharingStarted.Eagerly, ArchivedModel(emptyList(), ArchivedState.Loading))

  init {
    actions.open(this)
    refresh()
  }

  override fun refresh() {
    if (!job.isActive) return
    fetch?.cancel()
    base.update { Base(it.threads, it.projects, ArchivedState.Loading, null) }
    fetch =
      scope.launch {
        val outcome = port.call(archivedShell, ArchivedQuery(compactShell = true, compactIds = true))
        base.update { prior ->
          when (outcome) {
            is Outcome.Ok -> {
              val snapshot = outcome.value
              val threads = LinkedHashMap<String, ThreadSummary>()
              snapshot.threads.forEach { threads[it.id.value] = it }
              for ((thread, effect) in prior.landed) apply(threads, thread, effect)
              val projects = HashMap<String, String>()
              snapshot.projects.forEach { projects[it.id.value] = it.title }
              Base(threads, projects, ArchivedState.Ready, null)
            }
            Outcome.Offline -> Base(prior.threads, prior.projects, ArchivedState.Offline, null)
            is Outcome.Refused -> Base(prior.threads, prior.projects, ArchivedState.Failed, outcome.message)
            else -> Base(prior.threads, prior.projects, ArchivedState.Failed, null)
          }
        }
      }
  }

  override fun close() {
    actions.close(this)
    job.cancel()
  }

  override fun summary(thread: ThreadId): ThreadSummary? = base.value.threads[thread.value]

  override fun accepted(thread: ThreadId, effect: RowEffect) {
    base.update { prior ->
      val threads = LinkedHashMap(prior.threads)
      apply(threads, thread.value, effect)
      val landed = if (prior.state == ArchivedState.Loading) prior.landed + (thread.value to effect) else prior.landed
      Base(threads, prior.projects, prior.state, prior.message, landed)
    }
  }

  private fun apply(threads: MutableMap<String, ThreadSummary>, thread: String, effect: RowEffect) {
    when (effect) {
      RowEffect.Hide -> threads.remove(thread)
      is RowEffect.Title -> threads[thread]?.let { threads[thread] = it.copy(title = effect.title) }
      is RowEffect.Show -> threads[thread] = effect.summary
      is RowEffect.Change -> threads[thread]?.let { threads[thread] = effect.on(it) }
    }
  }

  private fun present(base: Base, actions: ActionsModel): ArchivedModel {
    val now = nowMs()
    val effects = HashMap<String, MutableList<RowEffect>>()
    val waiting = HashSet<String>()
    for (pending in actions.pending) {
      val effect = pending.archive ?: continue
      if (pending.env != env) continue
      effects.getOrPut(pending.thread.value) { ArrayList(1) }.add(effect)
      if (pending.patch?.marked == true) waiting += pending.thread.value
    }
    val rows = ArrayList<Pair<Long, ThreadListRow>>(base.threads.size + effects.size)
    for (summary in base.threads.values) {
      val mine = effects.remove(summary.id.value)
      if (mine != null && mine.takeAway()) continue
      rows += archivedAt(summary) to rowOf(summary, base, now, mine, summary.id.value in waiting)
    }
    for ((_, mine) in effects) {
      if (mine.takeAway()) continue
      val summary = mine.firstNotNullOfOrNull { (it as? RowEffect.Show)?.summary } ?: continue
      rows += archivedAt(summary) to rowOf(summary, base, now, mine, summary.id.value in waiting)
    }
    rows.sortByDescending { it.first }
    return ArchivedModel(rows.map { it.second }, base.state, base.message)
  }

  private fun List<RowEffect>.takeAway(): Boolean = lastOrNull { it === RowEffect.Hide || it is RowEffect.Show } === RowEffect.Hide

  private fun rowOf(summary: ThreadSummary, base: Base, now: Long, mine: List<RowEffect>?, waiting: Boolean): ThreadListRow {
    val row = presenter.rowOf(summary, (base.projects[summary.projectId.value] ?: listedProject(summary.projectId)).orEmpty(), now)
    if (mine == null) return row
    val title = mine.lastOrNull { it is RowEffect.Title }?.let { (it as RowEffect.Title).title } ?: row.title
    return row.copy(title = title, pending = waiting)
  }

  private fun archivedAt(summary: ThreadSummary): Long = summary.archivedAt.msOrNull() ?: Long.MAX_VALUE
}

internal class ClosedArchived(state: ArchivedState) : ArchivedHandle {
  override val model: StateFlow<ArchivedModel> = MutableStateFlow(ArchivedModel(emptyList(), state)).asStateFlow()

  override fun refresh() = Unit

  override fun close() = Unit
}
