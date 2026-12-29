package dev.deepu.fast.core.search

import dev.deepu.fast.core.EnvironmentId
import dev.deepu.fast.core.ProjectId
import dev.deepu.fast.core.domain.ThreadSearch
import dev.deepu.fast.core.domain.ToolResult
import dev.deepu.fast.core.engine.SessionIdentity
import dev.deepu.fast.core.present.ThreadListRow
import dev.deepu.fast.core.runtime.EnvironmentModel
import dev.deepu.fast.core.runtime.LinkStatus
import dev.deepu.fast.core.runtime.T3Core
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit

data class SearchScope(val computer: EnvironmentId? = null, val project: ProjectId? = null) {
  init { require(project == null || computer != null) }

  fun includes(id: EnvironmentId) = computer == null || id == computer

  fun includes(row: ThreadListRow) = includes(row.ref.environmentId) && (project == null || row.projectId == project)
}

data class SearchHost(val id: EnvironmentId, val label: String, val session: SessionIdentity?)
data class SearchPage(val host: SearchHost, val result: ThreadSearch?)
data class SearchProgress(val pages: List<SearchPage> = emptyList(), val pending: Int = 0, val hosts: List<SearchHost> = emptyList())

fun recentSearches(previous: List<String>, query: String): List<String> {
  val term = query.trim()
  if (term.isEmpty() || term.length > 200) return previous
  return (listOf(term) + previous.filterNot { it.equals(term, ignoreCase = true) }).take(8)
}

fun T3Core.search(query: String, scope: SearchScope, environments: List<EnvironmentModel>): Flow<SearchProgress> {
  val hosts = environments.filter { scope.includes(it.id) }.map { environment ->
    val shell = shell(environment.id)
    if (environment.link != LinkStatus.Online || shell == null) flowOf(SearchHost(environment.id, environment.label, null))
    else shell.map { SearchHost(environment.id, environment.label, it.confirmedSession) }.distinctUntilChanged()
  }
  val eligible = if (hosts.isEmpty()) flowOf(emptyList()) else combine(hosts) { it.toList() }
  return searchPages(query, eligible) { host, text ->
    val tools = tools(host.id)
    try {
      if (tools.identity !== host.session) return@searchPages null
      val result = tools.searchThreads(text, projectIds = listOfNotNull(scope.project), environmentLabel = host.label)
      if (result is ToolResult.Ok && result.session === host.session && shell(host.id)?.value?.confirmedSession === host.session) result.value else null
    } finally {
      tools.close()
    }
  }
}

@OptIn(ExperimentalCoroutinesApi::class)
internal fun searchPages(query: String, hosts: Flow<List<SearchHost>>, read: suspend (SearchHost, String) -> ThreadSearch?): Flow<SearchProgress> {
  val text = query.trim()
  if (text.length !in 2..200) return flowOf(SearchProgress())
  return hosts.flatMapLatest { current ->
    val live = current.filter { it.session != null }
    val start = SearchProgress(current.filter { it.session == null }.map { SearchPage(it, null) }, live.size, current)
    channelFlow {
      delay(240)
      val permits = Semaphore(3)
      for (host in live) launch {
        val result = permits.withPermit { read(host, text) }
        send(SearchPage(host, result))
      }
    }.runningFold(start) { progress, page -> progress.copy(pages = progress.pages + page, pending = progress.pending - 1) }
  }.buffer(0)
}
