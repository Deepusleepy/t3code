package dev.deepu.fast.core.commands

import dev.deepu.fast.core.engine.EnvironmentEngine
import dev.deepu.fast.core.engine.SessionPort
import dev.deepu.fast.core.files.Workspace
import dev.deepu.fast.core.lane.HostPort
import dev.deepu.fast.core.lane.Outcome
import dev.deepu.fast.core.lane.Rpc
import dev.deepu.fast.core.runtime.HostTools
import dev.deepu.fast.core.runtime.Registry
import dev.deepu.fast.core.runtime.T3Core
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive

interface CommandSource {
  suspend fun catalog(): CommandCatalog?
  suspend fun entries(query: String): List<Suggestion>
  fun current(): Boolean
}

fun T3Core.commandSource(workspace: Workspace, instance: String): CommandSource? {
  val registry = this as? Registry ?: return null
  val host = workspace.environment
  val engine = registry.engines.firstOrNull { it.owner.env == host } ?: return null
  val port = registry.port(host) ?: return null
  val session = port.sessions.value ?: return null
  val tools = registry.tools(host)
  if (tools.workspace(workspace.thread) != workspace) return null
  return SessionCommands(session, workspace, instance, engine, port, tools)
}

private class SessionCommands(
  private val session: SessionPort,
  private val workspace: Workspace,
  private val instance: String,
  private val engine: EnvironmentEngine,
  private val port: HostPort,
  private val tools: HostTools,
) : CommandSource {
  override fun equals(other: Any?) = other is SessionCommands &&
    session === other.session && workspace == other.workspace && instance == other.instance

  override fun hashCode() = (session.hashCode() * 31 + workspace.hashCode()) * 31 + instance.hashCode()

  override fun current() = port.sessions.value === session && tools.workspace(workspace.thread) == workspace

  private suspend fun <P, R> read(scope: String, rpc: Rpc<P, R>, payload: P): R? {
    fun allowed() = current() && engine.permissions.allows(scope)
    if (!allowed()) return null
    val answer = port.callOn(session, rpc, payload, ::allowed)
    return if (answer is Outcome.Ok && allowed()) answer.value else null
  }

  override suspend fun catalog() =
    read("orchestration:read", catalogRpc(instance, workspace.root), Unit)

  override suspend fun entries(query: String) =
    read("filesystem:read", entriesRpc(query), workspace.root).orEmpty()
}

object MentionMatcher {
  suspend fun search(source: CommandSource, query: String): List<Suggestion> {
    delay(200)
    val clipped = query.trim().take(256).dropLastWhile { it.isHighSurrogate() }
    val entries = source.entries(clipped)
    currentCoroutineContext().ensureActive()
    return if (source.current()) entries.take(LIMIT) else emptyList()
  }
}
