package dev.deepu.fast.core.issues

import dev.deepu.fast.core.EnvironmentId
import dev.deepu.fast.core.Owner
import dev.deepu.fast.core.engine.SessionIdentity
import dev.deepu.fast.core.facts.ProjectFacts
import dev.deepu.fast.core.lane.Outcome
import dev.deepu.fast.core.lane.Rpc
import dev.deepu.fast.core.pulls.MAX_REPLY
import dev.deepu.fast.core.runtime.LinkStatus
import dev.deepu.fast.core.runtime.Registry
import dev.deepu.fast.core.runtime.T3Core
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.isActive

data class IssuesHost(
  val owner: Owner,
  val online: Boolean,
  val canWrite: Boolean,
  val session: SessionIdentity? = null,
)

interface IssuesTransport {
  val hosts: Flow<List<IssuesHost>>
  val projects: Flow<Map<EnvironmentId, List<ProjectFacts>>>
  fun current(owner: Owner): Boolean
  suspend fun request(owner: Owner, method: String, payload: String): String
}

enum class IssueProblem { Offline, Denied, Unconfirmed, Malformed, Unsupported, Failed }

internal class IssueFailure(val problem: IssueProblem) : Exception()

fun T3Core.issuesTransport(): IssuesTransport = LiveIssues(runtime as Registry)

@OptIn(ExperimentalCoroutinesApi::class)
private class LiveIssues(private val registry: Registry) : IssuesTransport {
  private fun engine(owner: Owner) = registry.engines.firstOrNull { it.owner == owner && it.grantLease.isCurrent }

  override val hosts = registry.environments.flatMapLatest { environments ->
    val engines = registry.engines.associateBy { it.owner.env }
    val links = environments.mapNotNull { env ->
      val engine = engines[env.id] ?: return@mapNotNull null
      if (env.link == LinkStatus.NeedsPairing) return@mapNotNull null
      engine.sessions.map { session ->
        if (!engine.grantLease.isCurrent || !engine.permissions.allows("orchestration:read")) return@map null
        val live = session?.takeIf { env.link == LinkStatus.Online && !it.ended.isCompleted }
        IssuesHost(engine.owner, live != null, engine.permissions.allows("source-control:write"), live?.info?.await()?.identity)
      }
    }
    if (links.isEmpty()) flowOf(emptyList()) else combine(links) { it.filterNotNull() }
  }.distinctUntilChanged()

  override val projects = combine(hosts, registry.facts) { computers, facts ->
    computers.associate { it.owner.env to facts[it.owner.env]?.projects.orEmpty() }
  }.distinctUntilChanged()

  override fun current(owner: Owner) = engine(owner)?.permissions?.allows("orchestration:read") == true

  override suspend fun request(owner: Owner, method: String, payload: String): String {
    val port = registry.port(owner.env) ?: throw IssueFailure(IssueProblem.Offline)
    val session = port.sessions.value ?: throw IssueFailure(IssueProblem.Offline)
    val context = currentCoroutineContext()
    val write = method == "issues.comment" || method == "issues.update" || method == "issues.setState"
    fun valid() = context.isActive && current(owner) && port.sessions.value === session && !session.ended.isCompleted &&
      (!write || engine(owner)?.permissions?.allows("source-control:write") == true)
    val rpc = Rpc<String, String>(method, { json, out -> out.append(json) }) { reader ->
      if (reader.limit - reader.pos > MAX_REPLY) reader.fail("oversized issue reply")
      reader.readRaw()
    }
    return when (val result = port.callOn(session, rpc, payload, ::valid)) {
      is Outcome.Ok -> if (valid()) result.value else throw IssueFailure(IssueProblem.Offline)
      Outcome.NotPermitted -> throw IssueFailure(
        if (port.sessions.value !== session || session.ended.isCompleted) IssueProblem.Offline else IssueProblem.Denied,
      )
      Outcome.Unconfirmed -> throw IssueFailure(IssueProblem.Unconfirmed)
      Outcome.Offline -> throw IssueFailure(IssueProblem.Offline)
      is Outcome.Unreadable -> throw IssueFailure(IssueProblem.Malformed)
      is Outcome.Refused -> throw IssueFailure(if (result.tag == "Unsupported") IssueProblem.Unsupported else IssueProblem.Failed)
    }
  }
}
