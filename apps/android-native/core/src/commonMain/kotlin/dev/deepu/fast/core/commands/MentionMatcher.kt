package dev.deepu.fast.core.commands

import dev.deepu.fast.core.engine.EnvironmentEngine
import dev.deepu.fast.core.engine.SessionPort
import dev.deepu.fast.core.files.Workspace
import dev.deepu.fast.core.lane.HostPort
import dev.deepu.fast.core.lane.Outcome
import dev.deepu.fast.core.lane.Rpc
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
  val registry = runtime as? Registry ?: return null
  val host = workspace.environment
  val engine = registry.engines.firstOrNull { it.owner.env == host } ?: return null
  val port = registry.port(host) ?: return null
  val session = port.sessions.value ?: return null
  val tools = registry.tools(host)
  if (tools.workspace(workspace.thread) != workspace) return null
  return SessionCommands(session, workspace.root, instance, engine, port) { tools.workspace(workspace.thread) == workspace }
}

fun T3Core.draftCommands(host: dev.deepu.fast.core.EnvironmentId, root: String, instance: String): CommandSource? {
  val registry = runtime as? Registry ?: return null
  val engine = registry.engines.firstOrNull { it.owner.env == host } ?: return null
  val port = registry.port(host) ?: return null
  val session = port.sessions.value ?: return null
  fun valid(): Boolean {
    val shell = engine.shell.value
    return engine.grantLease.isCurrent && shell.confirmedSession != null && root.isNotBlank() &&
      (shell.state?.projects?.any { it.workspaceRoot == root && !it.archivedAt.isPresent } == true || facts.value[host]?.scratchRoot == root)
  }
  return if (valid()) SessionCommands(session, root, instance, engine, port, ::valid) else null
}

private class SessionCommands(
  private val session: SessionPort,
  private val root: String,
  private val instance: String,
  private val engine: EnvironmentEngine,
  private val port: HostPort,
  private val valid: () -> Boolean,
) : CommandSource {
  override fun equals(other: Any?) = other is SessionCommands &&
    session === other.session && root == other.root && valid === other.valid && instance == other.instance

  override fun hashCode() = (session.hashCode() * 31 + root.hashCode()) * 31 + instance.hashCode()

  override fun current() = port.sessions.value === session && !session.ended.isCompleted && valid()

  private suspend fun <P, R> read(scope: String, rpc: Rpc<P, R>, payload: P): R? {
    fun allowed() = current() && engine.permissions.allows(scope)
    if (!allowed()) return null
    val answer = port.callOn(session, rpc, payload, ::allowed)
    return if (answer is Outcome.Ok && allowed()) answer.value else null
  }

  override suspend fun catalog() =
    read("orchestration:read", catalogRpc(instance, root), Unit)

  override suspend fun entries(query: String) =
    read("filesystem:read", entriesRpc(query), root).orEmpty()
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
