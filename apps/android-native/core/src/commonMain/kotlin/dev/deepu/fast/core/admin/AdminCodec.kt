package dev.deepu.fast.core.admin

import dev.deepu.fast.core.wire.JsonReader
import dev.deepu.fast.core.wire.JsonWriter.quote

internal typealias Fields = Map<String, String>

internal fun String.fields(vararg keep: String): Fields {
  val reader = JsonReader(this)
  reader.beginObject()
  return buildMap {
    while (true) {
      val key = reader.nextKeyString() ?: break
      if (keep.isEmpty() || key in keep) put(key, reader.readRaw()) else reader.skipValue()
    }
    reader.expectEnd()
  }
}

internal fun String.elements(): List<String> {
  val reader = JsonReader(this)
  reader.beginArray()
  return buildList {
    while (reader.nextElement()) add(reader.readRaw())
    reader.expectEnd()
  }
}

internal fun Fields.text(key: String) = get(key)?.let { JsonReader(it).readStringOrNull() }
internal fun Fields.required(key: String) = requireNotNull(text(key)?.takeIf(String::isNotBlank))
internal fun Fields.value(key: String) = get(key)?.takeUnless { it == "null" }
internal fun Fields.flag(key: String, default: Boolean = false) = value(key)?.let { JsonReader(it).readBoolean() } ?: default
internal fun Fields.child(key: String) = value(key)?.fields().orEmpty()
internal fun Fields.json() = entries.joinToString(",", "{", "}") { quote(it.key) + ":" + it.value }
internal fun obj(vararg entries: Pair<String, String>) = mapOf(*entries).json()
private val slug = Regex("[a-zA-Z][a-zA-Z0-9_-]{0,63}")

internal object AdminCodec {
  fun config(host: AdminHost, json: String, page: AdminPage): AdminRow {
    val config = json.fields("settings", "providers", "managedPolicy")
    val settings = config.getValue("settings").fields("mcpServers", "providerInstances", "defaultModelSelection")
    val servers = if (page == AdminPage.Providers) emptyList() else settings.child("mcpServers").map { (name, raw) ->
      val data = raw.fields()
      server(name, data.child("transport"), data.flag("enabled", true))
    }
    val providers = if (page == AdminPage.Servers) emptyList() else {
      providers(config, settings.child("providerInstances").mapValues { it.value.fields() })
    }
    return AdminRow(host, servers, providers = providers,
      claude = ClaudeSettings.read(settings, config.child("managedPolicy")))
  }

  private fun providers(config: Fields, instances: Map<String, Fields>): List<AdminProvider> {
    val live = config.getValue("providers").elements().associate { raw ->
      val data = raw.fields("instanceId", "driver", "displayName", "enabled", "installed", "version",
        "installedVersion", "status", "auth", "setup", "versionAdvisory", "updateState", "models")
      data.required("instanceId") to data
    }
    return (live.keys + instances.keys).map { id -> provider(id, live[id].orEmpty(), instances[id]) }
  }

  const val providerSubscription = """{"omitKeybindings":true,"workspaceSnapshotsOnDemand":true,"providerCatalogsOnDemand":true,"checkStampDeltas":true,"providerStatusDeltas":true,"discoveryDeltas":true}"""

  fun providerEvent(row: AdminRow, json: String): AdminRow? {
    val event = json.fields("type", "config", "payload")
    return when (event.required("type")) {
      "snapshot", "compactSnapshot" -> {
        val next = config(row.host, event.getValue("config"), AdminPage.Providers)
        row.copy(providers = next.providers, claude = next.claude)
      }
      "providerStatuses" -> {
        val instances = row.providers.mapNotNull { p -> p.instance?.let { p.id to it } }.toMap()
        row.copy(providers = providers(event.child("payload"), instances))
      }
      "settingsUpdated", "settingsPatched", "providerStatusDeltas" -> null
      else -> row
    }
  }

  fun refreshedProvider(id: String, json: String): AdminProvider? {
    val data = json.fields("providers").getValue("providers").elements()
      .singleOrNull { it.fields("instanceId").text("instanceId") == id } ?: return null
    return provider(id, data.fields(), null)
  }

  fun updateResult(provider: AdminProvider, json: String): ProviderUpdate? {
    val target = json.fields("providers").getValue("providers").elements()
      .map { it.fields("instanceId", "driver", "updateState") }
      .single { it.text("instanceId") == provider.id && it.text("driver") == provider.driver }
    val status = target.child("updateState").text("status")
    return if (status == "failed" || status == "unchanged") ProviderUpdate(provider.id, status) else null
  }

  fun agents(json: String) = json.fields("servers").getValue("servers").elements().map { raw ->
    val data = raw.fields("name", "transport", "sources", "unsupported")
    val name = data.required("name")
    val agents = data.getValue("sources").elements().map { it.fields().required("agent") }.distinct()
    AgentServer(name, agents.joinToString(), data.text("unsupported") == "sse",
      data.value("transport")?.let { server(name, it.fields(), true).summary })
  }

  private fun server(name: String, transport: Fields, enabled: Boolean): McpServer {
    val command = when (transport.required("type")) {
      "stdio" -> true
      "http" -> false
      else -> throw AdminFailure(AdminProblem.Invalid)
    }
    val variables = transport.value(if (command) "env" else "headers")?.elements().orEmpty().map {
      val field = it.fields()
      val hidden = field.flag("valueRedacted")
      McpVariable(field.required("name"), if (hidden) "" else field.text("value").orEmpty(), field.flag("sensitive"), hidden)
    }
    return McpServer(name, if (command) Transport.Command else Transport.Url,
      transport.required(if (command) "command" else "url"),
      transport.value("args")?.elements().orEmpty().map { JsonReader(it).readString() },
      variables, enabled, transport.value("oauth"))
  }

  fun save(server: McpServer): String {
    require(server.validation() == null)
    val values = server.variables.joinToString(",", "[", "]") {
      buildMap {
        put("name", quote(it.name))
        put("value", quote(if (it.redacted) "" else it.value))
        put("sensitive", it.sensitive.toString())
        if (it.redacted) put("valueRedacted", "true")
      }.json()
    }
    val transport = when (server.type) {
      Transport.Command -> obj("type" to quote("stdio"), "command" to quote(server.endpoint),
        "args" to server.args.joinToString(",", "[", "]") { quote(it) }, "env" to values)
      Transport.Url -> buildMap {
        put("type", quote("http"))
        put("url", quote(server.endpoint))
        put("headers", values)
        server.oauth?.let { put("oauth", it) }
      }.json()
    }
    return patch(server.name, obj("enabled" to server.enabled.toString(), "transport" to transport))
  }

  fun remove(name: String) = patch(name, "null")
  private fun patch(name: String, value: String) = obj("patch" to obj("mcpServers" to obj(name to value)))

  private fun provider(id: String, data: Fields, instance: Fields?): AdminProvider {
    val driver = data.text("driver") ?: requireNotNull(instance).required("driver")
    require(slug.matches(id) && slug.matches(driver) && (instance == null || instance.required("driver") == driver))
    val auth = data.child("auth")
    val setup = data.child("setup")
    val advisory = data.child("versionAdvisory")
    val config = instance?.get("config")?.takeIf { it.startsWith("{") }?.fields("enabled")
    val enabled = data.flag("enabled", instance?.flag("enabled", true) == true && config?.get("enabled") != "false")
    return AdminProvider(id, driver, instance?.text("displayName") ?: data.text("displayName") ?: id,
      enabled, data.flag("installed"), data.text("installedVersion") ?: data.text("version"),
      data.text("status") ?: if (enabled) "unavailable" else "disabled", auth.text("status") ?: "unknown",
      auth.text("email"), auth.text("label"), auth.text("workspaceId"), setup.flag("canInstall"),
      setup.flag("canAuthenticate"), advisory.flag("canUpdate"), advisory.text("latestVersion"),
      data.child("updateState").text("status") in listOf("queued", "running"), instance,
      auth.flag("canLogout", setup.flag("canAuthenticate")),
      if (driver == CLAUDE_DRIVER) claudeModels(data) else emptyList(), auth.text("profileId"))
  }

  fun instance(provider: AdminProvider, enabled: Boolean?): String {
    val mutation = buildMap {
      put("operation", quote(if (enabled == null) "remove" else "upsert"))
      put("instanceId", quote(provider.id))
      if (enabled != null) {
        val fields = provider.instance.orEmpty().toMutableMap()
        fields["driver"] = quote(provider.driver)
        fields["enabled"] = enabled.toString()
        val config = fields["config"]?.takeIf { it.startsWith("{") }?.fields()
        if (enabled && config?.get("enabled") == "false") fields["config"] = (config + ("enabled" to "true")).json()
        put("instance", fields.json())
      }
    }
    return obj("patch" to "{}", "providerInstanceMutation" to mutation.json())
  }

  fun update(provider: AdminProvider) = obj("instanceId" to quote(provider.id), "provider" to quote(provider.driver))
  fun target(id: String) = obj("instanceId" to quote(id))
  fun signIn(id: String) = obj("instanceId" to quote(id), "callbackMode" to quote("client"))
  fun complete(auth: Setup.Auth, value: String) = obj("instanceId" to quote(auth.instanceId),
    "flowId" to quote(requireNotNull(auth.flowId)), "callbackUrl" to quote(value.trim()))

  fun cancel(install: Setup.Install) = obj("instanceId" to quote(install.instanceId),
    "operationId" to quote(requireNotNull(install.operationId)))
  fun respond(auth: Setup.Auth, accept: Boolean) = buildMap {
    put("instanceId", quote(auth.instanceId))
    put("flowId", quote(requireNotNull(auth.flowId)))
    if (accept) {
      put("interactionId", quote(requireNotNull(auth.consent)))
      put("response", obj("type" to quote("browser"), "action" to quote("accept")))
    }
  }.json()

  fun credentials(auth: Setup.Auth, values: Map<String, String>) = obj(
    "instanceId" to quote(auth.instanceId),
    "flowId" to quote(requireNotNull(auth.flowId)),
    "interactionId" to quote(requireNotNull(auth.interactionId)),
    "response" to obj("type" to quote("credentials"), "values" to values.mapValues { quote(it.value) }.json()),
  )

  fun install(provider: AdminProvider, json: String): Setup.Install {
    val data = json.fields()
    require(data.required("driver") == provider.driver)
    return Setup.Install(provider.id, data.required("phase"), data.text("operationId")?.takeIf(String::isNotBlank),
      data.value("downloadedBytes")?.toLong() ?: 0L, data["totalBytes"]?.toLongOrNull())
  }

  fun auth(id: String, json: String): Setup.Auth {
    val data = json.fields()
    require(data.required("instanceId") == id)
    val interaction = data.child("interaction")
    val type = interaction.text("type")
    val url = interaction.text("url") ?: data.text("authorizationUrl")
    require(url == null || webAddress(url))
    val fields = if (type != "credentials") emptyList() else interaction.getValue("fields").elements().map {
      val field = it.fields()
      CredentialField(field.required("name"), field.required("label"), field.flag("secret", true))
    }
    require(fields.size <= 16 && fields.distinctBy { it.name }.size == fields.size)
    return Setup.Auth(id, data.required("phase"), data.text("flowId")?.takeIf(String::isNotBlank), url,
      if (type == "deviceCode") interaction.required("userCode") else null,
      if (type == "browser" && interaction.flag("requiresConsent")) interaction.required("id") else null,
      type != null && type != "browser" && type != "deviceCode" && type != "credentials",
      type == "browser" && interaction.flag("acceptsCallback"),
      if (type == "credentials") interaction.required("id") else null, fields)
  }
}
