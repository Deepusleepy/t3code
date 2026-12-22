package dev.deepu.fast.core.newthread

import dev.deepu.fast.core.EnvironmentId
import dev.deepu.fast.core.ProjectId
import dev.deepu.fast.core.engine.SessionPort
import dev.deepu.fast.core.lane.HostPort
import dev.deepu.fast.core.lane.Outcome
import dev.deepu.fast.core.lane.wire.PlainRpcs
import dev.deepu.fast.core.lane.wire.ReadProjectFile
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

internal enum class FileAnswer {
  Reading, Local, Worktree, Failed;

  val settled: Boolean
    get() = this == Local || this == Worktree
}

internal class FileRead(val root: String, val visit: Int, val sessionEnd: Job, val answer: FileAnswer)

internal data class FileRequest(val environment: EnvironmentId, val project: ProjectId, val root: String, val session: SessionPort, val visit: Int)

/** What each project's t3.json asks for, read from its host at most once per visit and session. */
internal class ProjectFiles(private val port: (EnvironmentId) -> HostPort?) {
  private val reads = MutableStateFlow<Map<EnvironmentId, Map<ProjectId, FileRead>>>(emptyMap())
  private val visited = MutableStateFlow(0)

  val all: StateFlow<Map<EnvironmentId, Map<ProjectId, FileRead>>> = reads.asStateFlow()

  /** Counts what makes a project's t3.json worth reading again: a draft opening, and the user picking a project whose read failed. */
  val visits: StateFlow<Int> = visited.asStateFlow()

  fun visit() = visited.update { it + 1 }

  fun of(environment: EnvironmentId?): Map<ProjectId, FileRead> = environment?.let { reads.value[it] }.orEmpty()

  fun forget(environment: EnvironmentId) = reads.update { it - environment }

  /** Reads the t3.json of [pick] again when the last read of it failed. A good answer stands. */
  fun readAgain(environment: EnvironmentId?, pick: ProjectPick) {
    val project = (pick as? ProjectPick.Existing)?.id ?: return
    if (of(environment)[project]?.answer == FileAnswer.Failed) visit()
  }

  fun CoroutineScope.read(file: FileRequest) {
    val (environment, project, root, session, visit) = file
    val lane = port(environment) ?: return
    val request: FileRead
    while (true) {
      val all = reads.value
      val held = all[environment].orEmpty()
      val previous = held[project]?.takeIf { it.root == root }
      if (previous?.visit == visit && previous.sessionEnd === session.ended) return
      if (session.ended.isCompleted || lane.sessions.value !== session || visit != visited.value) return
      val next = FileRead(root, visit, session.ended, previous?.answer?.takeIf { it.settled } ?: FileAnswer.Reading)
      if (reads.compareAndSet(all, all + (environment to (held + (project to next))))) {
        request = next
        break
      }
    }
    launch {
      val read = lane.callOn(session, PlainRpcs.readProjectFile, ReadProjectFile(cwd = root, relativePath = PROJECT_FILE, allowMissing = true))
      val answer = if (read is Outcome.Ok) workspaceAskedBy(read.value) else FileAnswer.Failed
      if (answer == request.answer || (request.answer.settled && !answer.settled)) return@launch
      reads.update { all ->
        val held = all[environment] ?: return@update all
        if (held[project] !== request || visit != visited.value || lane.sessions.value !== session || session.ended.isCompleted) return@update all
        all + (environment to (held + (project to FileRead(root, visit, session.ended, answer))))
      }
    }
  }
}
