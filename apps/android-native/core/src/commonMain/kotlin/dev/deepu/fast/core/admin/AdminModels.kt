package dev.deepu.fast.core.admin

import dev.deepu.fast.core.Owner

enum class AdminPage { Servers, Providers, Both }
enum class AdminProblem { Offline, Denied, Invalid, Failed, Unconfirmed }

class AdminFailure(val problem: AdminProblem) : Exception()

data class AdminHost(
  val owner: Owner,
  val label: String,
  val connection: AdminConnection?,
  val canManage: Boolean,
  val canRead: Boolean = true,
)

data class AdminRow(
  val host: AdminHost,
  val servers: List<McpServer> = emptyList(),
  val agents: List<AgentServer> = emptyList(),
  val providers: List<AdminProvider> = emptyList(),
  val busy: Boolean = false,
  val problem: AdminProblem? = null,
  val setup: Setup? = null,
  val discoveryFailed: Boolean = false,
) {
  val writable get() = host.canManage && host.canRead && host.connection != null &&
    !busy && (problem == null || problem == AdminProblem.Failed)
}

data class McpVariable(
  val name: String,
  val value: String = "",
  val sensitive: Boolean = true,
  val redacted: Boolean = false,
) {
  override fun toString() = name
}

enum class Transport { Command, Url }

data class McpServer(
  val name: String,
  val type: Transport,
  val endpoint: String,
  val args: List<String> = emptyList(),
  val variables: List<McpVariable> = emptyList(),
  val enabled: Boolean = true,
  internal val oauth: String? = null,
) {
  override fun toString() = name

  val summary: String get() = when (type) {
    Transport.Command -> (listOf(endpoint.substringBefore(' ').substringBefore('=').substringBefore('?')) + args.indices.map(::argumentSummary)).joinToString(" ")
    Transport.Url -> publicAddress(endpoint)
  }

  fun argumentSummary(index: Int): String {
    val arg = args[index]
    return when {
      index > 0 && secretFlag.containsMatchIn(args[index - 1]) -> "•••"
      arg.contains("://") -> publicAddress(arg)
      arg.contains('=') -> arg.substringBefore('=') + "=•••"
      arg.startsWith("Bearer ", true) || arg.length > 32 -> "•••"
      else -> arg
    }
  }

  fun validation(): String? = when {
    !serverName.matches(name) || name == "t3-code" || name == "t3-code-direct" ->
      "Start with a lowercase letter. Use up to 48 lowercase letters, digits, underscores or hyphens. T3 names are reserved."
    endpoint.isBlank() -> if (type == Transport.Command) "Enter a command." else "Enter a URL."
    type == Transport.Url && !webAddress(endpoint) -> "Enter an HTTP or HTTPS URL without embedded credentials."
    variables.any { !(if (type == Transport.Command) envName else headerName).matches(it.name) } ->
      "Check the variable or header names."
    variables.distinctBy { if (type == Transport.Url) it.name.lowercase() else it.name }.size != variables.size ->
      "Each key needs a unique name."
    type == Transport.Url && variables.any { '\r' in it.value || '\n' in it.value } -> "Headers must fit on one line."
    else -> null
  }
}

private val serverName = Regex("[a-z][a-z0-9_-]{0,47}")
private val envName = Regex("[A-Za-z_][A-Za-z0-9_]*")
private val headerName = Regex("[!#$%&'*+.^_\u0060|~A-Za-z0-9-]+")
private val secretFlag = Regex("token|secret|password|auth|key|credential", RegexOption.IGNORE_CASE)
private val address = Regex("""https?://(?:[a-z0-9._-]+|\[[0-9a-f:]+])(?::\d{1,5})?(?:[/?#][^\s\\]*)?""", RegexOption.IGNORE_CASE)
internal fun webAddress(url: String) = url.length <= 16384 && address.matches(url) && url.none { it.isISOControl() }
private fun publicAddress(url: String) = if (webAddress(url)) url.substringBefore('?').substringBefore('#') else "Private URL"

data class AgentServer(val name: String, val source: String, val legacySse: Boolean, val summary: String?)

data class AdminProvider(
  val id: String,
  val driver: String,
  val name: String,
  val enabled: Boolean,
  val installed: Boolean,
  val version: String?,
  val status: String,
  val auth: String,
  val email: String?,
  val accountLabel: String?,
  val workspace: String?,
  val canInstall: Boolean,
  val canSignIn: Boolean,
  val canUpdate: Boolean,
  val latest: String?,
  val updating: Boolean,
  internal val instance: Map<String, String>?,
) {
  val configured get() = instance != null
  val isDefault get() = driver == id
  override fun toString() = id
}

data class ProviderOnHost(val row: AdminRow, val provider: AdminProvider)
data class AccountKey(val driver: String, val identity: String, val workspace: String?)

fun providerAccounts(rows: List<AdminRow>) = rows.flatMap { row ->
  row.providers.map { ProviderOnHost(row, it) }
}.groupBy { (_, provider) ->
  AccountKey(provider.driver, provider.email?.lowercase() ?: provider.id, provider.workspace)
}

sealed interface Setup {
  val instanceId: String
  val phase: String

  data class Install(
    override val instanceId: String,
    override val phase: String,
    val operationId: String?,
    val downloaded: Long,
    val total: Long?,
  ) : Setup

  data class Auth(
    override val instanceId: String,
    override val phase: String,
    val flowId: String?,
    val url: String?,
    val code: String?,
    val consent: String?,
    val unsupported: Boolean,
    val callback: String?,
  ) : Setup {
    override fun toString() = phase
  }
}
