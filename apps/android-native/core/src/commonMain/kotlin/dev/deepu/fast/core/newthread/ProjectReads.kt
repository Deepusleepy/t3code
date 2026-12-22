package dev.deepu.fast.core.newthread

import dev.deepu.fast.core.EnvironmentId
import dev.deepu.fast.core.ProjectId
import dev.deepu.fast.core.engine.SessionPort
import dev.deepu.fast.core.lane.HostPort
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

internal class ProjectRead<A>(val root: String, val visit: Int, val sessionEnd: Job, val answer: A)

/** What an open draft wants to know of its project. [asksFile] says that the project's t3.json decides something. */
internal data class ProjectRequest(val environment: EnvironmentId, val project: ProjectId, val root: String, val session: SessionPort, val visit: Int, val asksFile: Boolean)

/**
 * One thing each project's host is asked about it, at most once per visit and session. The last good answer stands until a
 * newer one comes, unless it is not one that [lasts]. A host that takes longer than [SLOW_MS] counts as [failed] until it does answer.
 */
internal class ProjectReads<A>(
  private val scope: CoroutineScope,
  private val port: (EnvironmentId) -> HostPort?,
  private val visits: StateFlow<Int>,
  private val reading: A,
  private val failed: A,
  private val lasts: (A) -> Boolean = { true },
  private val ask: suspend HostPort.(SessionPort, root: String) -> A,
) {
  private val reads = MutableStateFlow<Map<EnvironmentId, Map<ProjectId, ProjectRead<A>>>>(emptyMap())

  val all: StateFlow<Map<EnvironmentId, Map<ProjectId, ProjectRead<A>>>> = reads.asStateFlow()

  fun of(environment: EnvironmentId?): Map<ProjectId, ProjectRead<A>> = environment?.let { reads.value[it] }.orEmpty()

  fun hasFailed(environment: EnvironmentId?, project: ProjectId): Boolean = of(environment)[project]?.answer == failed

  fun forget(environment: EnvironmentId) = reads.update { it - environment }

  private fun isGood(answer: A) = answer != reading && answer != failed

  fun read(request: ProjectRequest) {
    val (environment, project, root, session, visit) = request
    val lane = port(environment) ?: return
    var mine: ProjectRead<A>
    while (true) {
      val all = reads.value
      val held = all[environment].orEmpty()
      val previous = held[project]?.takeIf { it.root == root }
      if (previous?.visit == visit && previous.sessionEnd === session.ended) return
      if (session.ended.isCompleted || lane.sessions.value !== session || visit != visits.value) return
      mine = ProjectRead(root, visit, session.ended, previous?.answer?.takeIf { isGood(it) && lasts(it) } ?: reading)
      if (reads.compareAndSet(all, all + (environment to (held + (project to mine))))) break
    }
    fun settle(answer: A) {
      if (answer == mine.answer || (isGood(mine.answer) && !isGood(answer))) return
      val next = ProjectRead(root, visit, session.ended, answer)
      reads.update { all ->
        val held = all[environment] ?: return
        if (held[project] !== mine || visit != visits.value || lane.sessions.value !== session || session.ended.isCompleted) return
        all + (environment to (held + (project to next)))
      }
      mine = next
    }
    scope.launch {
      val answer = async { lane.ask(session, root) }
      if (withTimeoutOrNull(SLOW_MS) { answer.join() } == null) settle(failed)
      settle(answer.await())
    }
  }

  companion object {
    const val SLOW_MS = 5_000L
  }
}
