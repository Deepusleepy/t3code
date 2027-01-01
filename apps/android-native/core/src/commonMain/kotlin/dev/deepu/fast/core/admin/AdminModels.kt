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
  val canOperate: Boolean = canManage,
  val canWriteSettings: Boolean = false,
  val canReadPeers: Boolean = false,
  val canWritePeers: Boolean = false,
  val canGrantFullAccess: Boolean = false,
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
  val updateResult: ProviderUpdate? = null,
  val claude: ClaudeSettings = ClaudeSettings(),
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
    Transport.Command -> if (executable.matches(endpoint)) endpoint else "Private command"
    Transport.Url -> publicAddress(endpoint)
  }

  fun validation(): String? = when {
    !serverName.matches(name) || name == "t3-code" || name == "t3-code-direct" ->
      "Start with a lowercase letter. Use up to 48 lowercase letters, digits, underscores or hyphens. T3 names are reserved."
    endpoint.isBlank() -> if (type == Transport.Command) "Enter a command." else "Enter a URL."
    type == Transport.Url && !mcpAddress(endpoint) -> "Enter an HTTP or HTTPS URL without embedded credentials."
    variables.any { !(if (type == Transport.Command) envName else headerName).matches(it.name) } ->
      "Check the variable or header names."
    variables.distinctBy { if (type == Transport.Url) it.name.lowercase() else it.name }.size != variables.size ->
      "Each key needs a unique name."
    variables.any { it.sensitive && !it.redacted && it.value.isBlank() } -> "Enter a value for each sensitive key."
    type == Transport.Url && variables.any { '\r' in it.value || '\n' in it.value } -> "Headers must fit on one line."
    else -> null
  }
}

private val serverName = Regex("[a-z][a-z0-9_-]{0,47}")
private val envName = Regex("[A-Za-z_][A-Za-z0-9_]*")
private val headerName = Regex("[!#$%&'*+.^_\u0060|~A-Za-z0-9-]+")
private val executable = Regex("""[a-zA-Z0-9._/-]+""")
private val reference = Regex("""\$\{(?:env:)?[A-Za-z_][A-Za-z0-9_]*(?::-([^}]*))?\}""")
private val address = Regex("""(https?://(?:[a-z0-9._-]+|\[[0-9a-f:]+])(?::(\d{1,5}))?)(?:[/?#][^\s\\]*)?""", RegexOption.IGNORE_CASE)

private fun mcpAddress(url: String): Boolean {
  if (url.length > 16384) return false
  val expanded = reference.replace(url) {
    it.groups[1]?.value ?: when {
      it.range.first != 0 -> "1"
      url.startsWith("://", it.range.last + 1) -> "https"
      else -> "https://example.org"
    }
  }
  return "\${" !in expanded && webAddress(expanded)
}

private fun origin(url: String): String? {
  if (url.length > 16384 || url.any { it.isISOControl() }) return null
  val match = address.matchEntire(url) ?: return null
  if ((match.groups[2]?.value?.toInt() ?: 0) > 65535) return null
  return match.groupValues[1]
}

internal fun webAddress(url: String) = origin(url) != null
fun publicAddress(url: String) = origin(url) ?: "Private URL"

data class AgentServer(val name: String, val source: String, val legacySse: Boolean, val summary: String?)

data class ProviderUpdate(val instanceId: String, val status: String)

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
  val canLogout: Boolean = false,
  val models: List<String> = emptyList(),
  val profileId: String? = null,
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

data class CredentialField(val name: String, val label: String, val secret: Boolean)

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
    val acceptsCallback: Boolean,
    val interactionId: String?,
    val fields: List<CredentialField>,
  ) : Setup {
    override fun toString() = phase
  }
}
