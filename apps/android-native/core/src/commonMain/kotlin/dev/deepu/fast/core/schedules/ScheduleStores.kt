package dev.deepu.fast.core.schedules

import dev.deepu.fast.core.Owner
import dev.deepu.fast.core.ThreadRef
import dev.deepu.fast.core.wire.JsonWriter.quote
import dev.deepu.fast.core.wire.WireFault
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*

data class HostPage<T>(
  val host: ScheduleHost,
  val data: T? = null,
  val loading: Boolean = host.online,
  val problem: String? = null,
  val busy: Boolean = false,
  val actionError: String? = null,
) {
  val writable get() = host.online && host.canOperate && !busy && !loading && problem == null
}

private fun Exception.description(): String = when (this) {
  is CancellationException -> throw this
  is WireFault -> "Unreadable host response"
  else -> message?.take(200) ?: "Request failed"
}

private class HostFeed<T>(
  private val scope: CoroutineScope,
  private val source: ScheduleSource,
  private val worker: CoroutineDispatcher,
  private val method: String,
  private val input: String,
  private val decode: (T?, String) -> T,
) {
  private val pages = MutableStateFlow<Map<Owner, HostPage<T>>>(emptyMap())
  val state = pages.asStateFlow()
  private val streams = mutableMapOf<Owner, Job>()
  private val actions = mutableMapOf<Owner, Job>()
  private var observer: Job? = null

  fun open() {
    if (observer != null) return
    observer = scope.launch {
      source.hosts.collect { hosts ->
        ensureActive()
        val before = pages.value
        val next = hosts.associate { host ->
          val previous = before[host.owner]
          val page = when {
            previous == null -> HostPage<T>(host)
            previous.host.connection != host.connection || previous.host.online != host.online ||
              previous.host.canOperate != host.canOperate -> HostPage(host, previous.data)
            else -> previous.copy(host = host)
          }
          host.owner to page
        }
        for ((owner, page) in before) {
          val host = next[owner]?.host
          if (host == null || host.connection != page.host.connection || host.online != page.host.online ||
            host.canOperate != page.host.canOperate) {
            streams.remove(owner)?.cancel()
            actions.remove(owner)?.cancel()
          }
        }
        pages.value = next
        for (host in hosts) if (host.online && host.owner !in streams) listen(host)
      }
    }
  }

  private fun patch(owner: Owner, change: (HostPage<T>) -> HostPage<T>) {
    val page = pages.value[owner] ?: return
    pages.value = pages.value + (owner to change(page))
  }

  private fun listen(host: ScheduleHost) {
    val owner = host.owner
    streams.remove(owner)?.cancel()
    patch(owner) { it.copy(loading = true, problem = null) }
    streams[owner] = scope.launch {
      var previous: T? = null
      try {
        source.subscribe(host, method, input).map { text ->
          decode(previous, text).also { previous = it }
        }.flowOn(worker).buffer(0).collect { snapshot ->
          ensureActive()
          patch(owner) { it.copy(data = snapshot, loading = false, problem = null) }
        }
        error("Subscription ended")
      } catch (failure: Exception) {
        ensureActive()
        val problem = failure.description()
        patch(owner) { it.copy(data = if (failure is AccessDenied) null else it.data, loading = false, problem = problem) }
      }
    }
  }

  fun refresh() {
    for (page in pages.value.values) if (page.host.online && !page.busy) listen(page.host)
  }

  fun mutate(owner: Owner, tag: String, payload: String, apply: (T, String) -> T, done: () -> Unit) {
    val page = pages.value[owner] ?: return
    if (!page.writable || page.data == null) return
    patch(owner) { it.copy(busy = true, actionError = null) }
    actions[owner] = scope.launch {
      try {
        val response = withContext(worker) { source.request(page.host, tag, payload) }
        ensureActive()
        patch(owner) { current ->
          val data = current.data?.let { apply(it, response) }
          current.copy(busy = false, data = data)
        }
      } catch (failure: Exception) {
        ensureActive()
        val message = failure.description()
        patch(owner) { it.copy(busy = false, actionError = message) }
        return@launch
      }
      done()
    }
  }

  fun exit() {
    observer?.cancel()
    observer = null
    streams.values.forEach { it.cancel() }
    actions.values.forEach { it.cancel() }
    streams.clear()
    actions.clear()
    pages.value = emptyMap()
  }
}

class SchedulesStore(scope: CoroutineScope, private val source: ScheduleSource, private val worker: CoroutineDispatcher = Dispatchers.Default) {
  private val feed = HostFeed<TaskList>(scope, source, worker, "scheduledTasks.subscribe", "{}") { _, text -> taskList(text) }
  val state = feed.state
  fun open() = feed.open()
  fun refresh() = feed.refresh()
  fun exit() = feed.exit()

  suspend fun branches(owner: Owner, project: dev.deepu.fast.core.ProjectId): List<String> {
    val host = state.value[owner]?.host?.takeIf { it.online } ?: return emptyList()
    return withContext(worker) { source.branches(host, project) }
  }

  private fun change(owner: Owner, method: String, input: String, id: String?, done: () -> Unit) {
    feed.mutate(owner, "scheduledTasks.$method", input, { list, text ->
      val task = taskReply(text)
      require(id == null || task.id == id)
      val existing = list.tasks.firstOrNull { it.id == task.id }
      when {
        existing == null && id == null -> list.copy(tasks = listOf(task) + list.tasks)
        existing == null || existing.updatedAt > task.updatedAt -> list
        else -> list.copy(tasks = list.tasks.map { if (it.id == task.id) task else it })
      }
    }, done)
  }

  fun save(owner: Owner, draft: TaskDraft, original: ScheduledTask? = null, done: () -> Unit = {}) {
    val host = state.value[owner]?.host ?: return
    val bound = original?.threadId != null && original.draft.project == draft.project
    val task = if (bound) {
      original.draft.copy(title = draft.title, prompt = draft.prompt, schedule = draft.schedule, enabled = draft.enabled)
    } else {
      val permissions = host.permissions(draft.project, draft.model)
      val mode = draft.runtimeMode ?: permissions.default?.taskWire
      if (permissions.modes.none { it.taskWire == mode }) return
      draft.copy(runtimeMode = mode)
    }
    change(owner, "upsert", task.upsert(original), original?.id, done)
  }

  fun enabled(owner: Owner, id: String, enabled: Boolean) =
    change(owner, "setEnabled", json("id" to quote(id), "enabled" to enabled.toString()), id) {}

  fun runNow(owner: Owner, id: String) = change(owner, "runNow", json("id" to quote(id)), id) {}

  fun delete(owner: Owner, id: String, done: () -> Unit = {}) {
    feed.mutate(owner, "scheduledTasks.delete", json("id" to quote(id)), { list, text ->
      require(Fields(text).required("id") == id)
      list.copy(tasks = list.tasks.filterNot { it.id == id })
    }, done)
  }
}

data class RunRow(val owner: Owner, val run: WorkflowRun, val needsInput: Boolean)

fun Map<Owner, HostPage<RunList>>.rows(filter: RunFilter) = values.flatMap { page ->
  val list = page.data ?: return@flatMap emptyList()
  list.roots(filter).map { RunRow(page.host.owner, it, it.id in list.needsInput) }
}.sortedWith(compareByDescending<RunRow> { it.needsInput }.thenByDescending { it.run.active }.thenByDescending { it.run.updatedAt })

data class RunView(
  val owner: Owner,
  val id: String,
  val detail: RunDetail? = null,
  val loading: Boolean = true,
  val problem: String? = null,
)

data class Transcript(val ref: ThreadRef, val lines: List<String> = emptyList(), val problem: String? = null)

private data class DetailKey(
  val host: ScheduleHost,
  val loading: Boolean,
  val revision: Long?,
  val runs: List<WorkflowRun>,
  val questions: List<Question>,
)

class WorkflowRunsStore(
  private val scope: CoroutineScope,
  private val source: ScheduleSource,
  private val worker: CoroutineDispatcher = Dispatchers.Default,
) {
  private val feed = HostFeed(scope, source, worker, "workflows.subscribe", """{"changes":true}""", ::runList)
  val state = feed.state
  private val view = MutableStateFlow<RunView?>(null)
  val selected = view.asStateFlow()
  private val messages = MutableStateFlow<Transcript?>(null)
  val transcript = messages.asStateFlow()
  private var detailJob: Job? = null
  private var transcriptJob: Job? = null

  fun open() = feed.open()
  fun refresh() = feed.refresh()
  fun exit() {
    dismiss()
    feed.exit()
  }

  fun dismiss() {
    closeTranscript()
    detailJob?.cancel()
    detailJob = null
    view.value = null
  }

  fun closeTranscript() {
    transcriptJob?.cancel()
    transcriptJob = null
    messages.value = null
  }

  fun showTranscript(step: WorkflowStep) {
    val run = view.value ?: return
    val ref = step.reference(run.owner.env) ?: return
    closeTranscript()
    messages.value = Transcript(ref)
    transcriptJob = scope.launch {
      state.map { pages -> pages.values.firstOrNull { it.host.owner.env == ref.environmentId }?.host }
        .distinctUntilChanged().collectLatest { host ->
          if (host == null || !host.online) {
            messages.value = Transcript(ref, problem = "Thread host offline")
            return@collectLatest
          }
          try {
            source.transcript(host, ref.threadId).flowOn(worker).conflate().collect {
              currentCoroutineContext().ensureActive()
              messages.value = Transcript(ref, it.takeLast(32))
            }
          } catch (failure: Exception) {
            currentCoroutineContext().ensureActive()
            messages.value = Transcript(ref, problem = failure.description())
          }
        }
    }
  }

  fun select(owner: Owner, id: String) {
    if (owner !in state.value) return
    dismiss()
    view.value = RunView(owner, id)
    watchDetail(owner, id)
  }

  private fun watchDetail(owner: Owner, id: String) {
    detailJob?.cancel()
    detailJob = scope.launch {
      state.map { it[owner] }.distinctUntilChangedBy { page ->
        page?.let {
          DetailKey(it.host, it.loading, it.data?.revision,
            it.data?.runs.orEmpty().filter { run -> run.id == id || run.parent == id },
            it.data?.questions.orEmpty().filter { question -> question.runId == id })
        }
      }.collectLatest { page ->
        if (page == null || page.data == null && page.problem != null) {
          dismiss()
          return@collectLatest
        }
        if (!page.host.online || page.loading) {
          view.value = view.value?.copy(loading = page.loading, problem = if (page.loading) null else "Host offline")
          return@collectLatest
        }
        try {
          val detail = withContext(worker) {
            runDetail(source.request(page.host, "workflows.get", json("runId" to quote(id))))
          }
          currentCoroutineContext().ensureActive()
          require(detail.run.id == id)
          view.value = RunView(owner, id, detail, false)
        } catch (failure: Exception) {
          currentCoroutineContext().ensureActive()
          val problem = failure.description()
          view.value = view.value?.copy(loading = false, problem = problem, detail = if (failure is AccessDenied) null else view.value?.detail)
        }
      }
    }
  }

  private fun act(run: RunView, method: String, extra: List<Pair<String, String?>> = emptyList(), done: () -> Unit = {}) {
    if (view.value?.owner != run.owner || view.value?.id != run.id) return
    val input = json("runId" to quote(run.id), *extra.toTypedArray())
    feed.mutate(run.owner, "workflows.$method", input, { list, _ -> list }) {
      if (view.value?.owner == run.owner && view.value?.id == run.id) {
        watchDetail(run.owner, run.id)
        done()
      }
    }
  }

  fun answer(run: RunView, question: Question, choice: AnswerChoice, rationale: String, done: () -> Unit = {}) {
    val reason = rationale.trim().takeIf { it.isNotEmpty() }
    if (question.runId != run.id || choice !in question.choices || choice.requireReason && reason == null) return
    act(run, "answer", listOf("name" to quote(question.name), "choice" to quote(choice.value), "reason" to reason?.let(::quote)), done)
  }

  fun resume(run: RunView) = act(run, "resume")
  fun cancel(run: RunView, reason: String? = null, done: () -> Unit = {}) =
    act(run, "cancel", listOf("reason" to reason?.trim()?.takeIf { it.isNotEmpty() }?.let(::quote)), done)
}
