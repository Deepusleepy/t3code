package dev.deepu.fast.core.admin

import dev.deepu.fast.core.EnvironmentId
import dev.deepu.fast.core.Owner
import kotlin.test.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.test.*
import kotlinx.serialization.json.*

@OptIn(ExperimentalCoroutinesApi::class)
class AdminStoreTest {
  private val config = """
    {"settings":{"providerInstances":{"work":{"driver":"codex","enabled":true,"config":{"unrecognized":42},
      "environment":[{"name":"KEY","sensitive":true,"value":"","valueRedacted":true}]}},
      "mcpServers":{"docs":{"transport":{"type":"http","url":"https://example.org/mcp?key=hidden",
        "headers":[{"name":"Authorization","value":"","sensitive":true,"valueRedacted":true}],
        "oauth":{"clientId":"example","clientSecret":{"value":"","valueRedacted":true,"sensitive":true}}}}}},
      "providers":[{"instanceId":"work","driver":"codex","displayName":"Work","enabled":true,
        "installed":true,"version":"1","status":"ready","auth":{"status":"authenticated","email":"sam@example.org","workspaceId":"one"},
        "setup":{"canInstall":true,"canAuthenticate":true},"versionAdvisory":{"canUpdate":true,"latestVersion":"2"}}]}
  """.trimIndent()
  private val installing = """{"driver":"codex","operationId":"op-1","phase":"downloading","downloadedBytes":1,"totalBytes":10}"""
  private val waiting = """{"instanceId":"work","phase":"waiting","flowId":"f","interaction":{"type":"deviceCode","id":"a","url":"https://example.org/start","userCode":"ABCD"}}"""

  private inner class Host(label: String = "Home") : AdminConnection {
    val host = AdminHost(Owner(EnvironmentId(label), 1), label, this, true)
    val calls = mutableListOf<Pair<String, JsonObject>>()
    val events = MutableSharedFlow<String>()
    val configs = MutableSharedFlow<String>()
    var respond: suspend (String) -> String = { method ->
      when (method) {
        "server.getConfig" -> config
        "tools.agentMcpServers" -> """{"servers":[{"name":"old","unsupported":"sse","sources":[{"agent":"Claude"}]}]}"""
        "provider.install.start" -> installing
        "provider.install.cancel" -> installing.replace("downloading", "cancelled")
        "provider.auth.start" -> waiting
        "server.updateProvider" -> config
        else -> "{}"
      }
    }

    override suspend fun call(method: String, payload: String): String {
      calls.add(method to Json.parseToJsonElement(payload).jsonObject)
      return respond(method)
    }

    override fun subscribe(method: String, payload: String) = if (method == "subscribeServerConfig") configs else events
    fun last(method: String) = calls.last { it.first == method }.second
    fun mutation() = last("server.updateSettings").getValue("providerInstanceMutation").jsonObject
    fun patch() = last("server.updateSettings").getValue("patch").jsonObject.getValue("mcpServers").jsonObject
  }

  @Test fun hidesArgumentsAndUrlSecretsIncludingDiscoveredServers() {
    val args = listOf("private", "--header", "Authorization: Bearer private", "--auth=private", "-Hprivate", "--", "-private")
    val server = McpServer("local", Transport.Command, "node", args)
    assertFalse("private" in server.summary)
    val url = "https://example.org/private/mcp?token=private#private"
    assertFalse("private" in McpServer("remote", Transport.Url, url).summary)
    assertFalse("private" in McpServer("remote", Transport.Url, "https://private@example.org/mcp").summary)
    assertFalse("private" in server.copy(endpoint = "node private").summary)
    val agents = AdminCodec.agents("""{"servers":[
      {"name":"remote","sources":[],"transport":{"type":"http","url":"$url"}},
      {"name":"local","sources":[],"transport":{"type":"stdio","command":"node","args":["private"]}}]}""")
    assertFalse("private" in agents.toString())
  }

  @Test fun validatesReferencesPortsAndSensitiveReplacements() {
    val server = McpServer("remote", Transport.Url, "\${MCP_URL}")
    assertNull(server.validation())
    assertNull(server.copy(endpoint = "\${SCHEME}://example.org/mcp").validation())
    assertNull(server.copy(endpoint = "\${SCHEME}://\${HOST}:65535/\${PATH}").validation())
    assertNotNull(server.copy(endpoint = "\${SCHEME}://\${HOST}:65536/\${PATH}").validation())
    assertNull(server.copy(endpoint = "https://\${env:HOST}:\${PORT}/mcp").validation())
    assertNull(server.copy(endpoint = "\${MCP_URL:-https://example.org/mcp}").validation())
    assertNull(server.copy(endpoint = "https://example.org:65535").validation())
    assertNotNull(server.copy(endpoint = "https://example.org:65536").validation())
    assertFalse(webAddress(server.endpoint))
    assertNotNull(server.copy(variables = listOf(McpVariable("Key"))).validation())
    assertNull(server.copy(variables = listOf(McpVariable("Key", redacted = true))).validation())
  }

  @Test fun refusesHiddenOrReplacedSetupIds() = runTest {
    val client = Host()
    val store = AdminStore(backgroundScope, flowOf(listOf(client.host)), StandardTestDispatcher(testScheduler))
    fun row() = store.state.value.single()
    store.open(AdminPage.Providers)
    runCurrent()
    store.signIn(row(), row().providers.single())
    runCurrent()
    client.events.emit(waiting.replace("\"f\"", "null"))
    runCurrent()
    assertNull(row().setup)
    assertEquals(AdminProblem.Unconfirmed, row().problem)
    store.refresh()
    runCurrent()
    store.install(row(), row().providers.single())
    runCurrent()
    client.events.emit(installing.replace("\"op-1\"", "null"))
    runCurrent()
    assertNull(row().setup)
    assertEquals(AdminProblem.Unconfirmed, row().problem)
    assertEquals(0, client.events.subscriptionCount.value)
  }

  @Test fun usesOnlyAdvertisedSignInInteractions() {
    fun auth(interaction: String) = AdminCodec.auth("work",
      """{"instanceId":"work","flowId":"f","phase":"waiting","interaction":$interaction}""")
    val browser = auth("""{"type":"browser","id":"i","url":"https://example.org","requiresConsent":false,"acceptsCallback":true,"callbackKind":"code"}""")
    assertTrue(browser.acceptsCallback)
    val credentials = auth("""{"type":"credentials","id":"i","fields":[{"name":"key","label":"API key","secret":true}]}""")
    assertFalse(credentials.unsupported)
    assertFalse(credentials.acceptsCallback)
    assertEquals(listOf(CredentialField("key", "API key", true)), credentials.fields)
  }

  @Test fun dismissingInFlightCredentialsStopsTheRequestAndCannotAdoptAnotherFlow() = runTest {
    val client = Host()
    val reply = CompletableDeferred<String>()
    lateinit var submission: Job
    val prompt = """{"instanceId":"work","flowId":"f","phase":"waiting","interaction":{"type":"credentials","id":"c","fields":[{"name":"key","label":"API key","secret":true}]}}"""
    client.respond = { method ->
      when (method) {
        "provider.auth.start" -> prompt
        "provider.auth.respond" -> {
          submission = currentCoroutineContext().job
          withContext(NonCancellable) { reply.await() }
        }
        else -> config
      }
    }
    val store = AdminStore(backgroundScope, flowOf(listOf(client.host)), StandardTestDispatcher(testScheduler))
    fun row() = store.state.value.single()
    store.open(AdminPage.Providers)
    runCurrent()
    store.signIn(row(), row().providers.single())
    runCurrent()
    store.submitCredentials(row(), mapOf("key" to "private"))
    runCurrent()
    assertEquals(Json.parseToJsonElement("""{"instanceId":"work","flowId":"f","interactionId":"c","response":{"type":"credentials","values":{"key":"private"}}}"""),
      client.last("provider.auth.respond"))
    assertTrue(row().busy)
    store.cancel(row())
    assertTrue(submission.isCancelled)
    assertNull(row().setup)
    assertFalse(row().busy)
    runCurrent()
    assertEquals(Json.parseToJsonElement("""{"instanceId":"work","flowId":"f"}"""), client.last("provider.auth.cancel"))
    reply.complete(waiting.replace("\"f\"", "\"other\""))
    runCurrent()
    assertNull(row().setup)
    assertTrue(row().writable)
    assertEquals(0, client.events.subscriptionCount.value)
  }

  @Test fun followsProviderReconciliationAcrossRefreshAfterAnInitiallyStaleSnapshot() = runTest {
    val client = Host()
    val store = AdminStore(backgroundScope, flowOf(listOf(client.host)), StandardTestDispatcher(testScheduler))
    fun row() = store.state.value.single()
    val outgoing = store.open(AdminPage.Servers)
    val incoming = store.open(AdminPage.Providers)
    runCurrent()
    store.exit(outgoing)
    store.setEnabled(row(), row().providers.single(), false)
    runCurrent()
    val disabled = config.replace("\"enabled\":true", "\"enabled\":false")
    client.configs.emit("""{"version":1,"type":"snapshot","config":$config}""")
    client.configs.emit("""{"version":1,"type":"providerStatuses","payload":$disabled}""")
    runCurrent()
    assertFalse(row().providers.single().enabled)
    store.refresh()
    runCurrent()
    assertTrue(row().providers.single().enabled)
    assertEquals(1, client.configs.subscriptionCount.value)
    client.configs.emit("""{"version":1,"type":"providerStatuses","payload":$disabled}""")
    runCurrent()
    assertFalse(row().providers.single().enabled)
    store.remove(row(), row().providers.single())
    runCurrent()
    client.configs.emit("""{"version":1,"type":"snapshot","config":{"settings":{},"providers":[]}}""")
    runCurrent()
    assertTrue(row().providers.isEmpty())
    store.exit(incoming)
    runCurrent()
    assertEquals(0, client.configs.subscriptionCount.value)
  }

  @Test fun scopedPatchesPreserveMaskedHeadersAndOauth() = runTest {
    val client = Host()
    val store = AdminStore(this, flowOf(listOf(client.host)), StandardTestDispatcher(testScheduler))
    fun row() = store.state.value.single()
    store.open(AdminPage.Servers)
    runCurrent()
    val nullable = AdminCodec.config(client.host, """{"settings":{"mcpServers":{
      "a":{"enabled":null,"transport":{"type":"stdio","command":"node","args":null,"env":null}},
      "b":{"transport":{"type":"http","url":"https://example.org","headers":null}}}}}""", AdminPage.Servers)
    assertTrue(nullable.servers.all { it.enabled && it.args.isEmpty() && it.variables.isEmpty() })
    val docs = row().servers.single()
    assertEquals("https://example.org", docs.summary)
    assertTrue(row().agents.single().legacySse)
    store.save(row(), docs.copy(enabled = false), docs)
    runCurrent()
    val saved = client.patch().getValue("docs").jsonObject
    assertEquals(JsonPrimitive(false), saved["enabled"])
    val transport = saved.getValue("transport").jsonObject
    assertEquals(JsonPrimitive(true), transport.getValue("headers").jsonArray.single().jsonObject["valueRedacted"])
    assertTrue("clientSecret" in transport.getValue("oauth").jsonObject)
    val command = McpServer("local", Transport.Command, "node", listOf("a b", "--token", "private"),
      listOf(McpVariable("TOKEN", "private")))
    assertFalse("private" in command.summary + command)
    store.save(row(), command)
    runCurrent()
    val added = client.patch().getValue("local").jsonObject.getValue("transport").jsonObject
    assertEquals(JsonPrimitive("stdio"), added["type"])
    assertEquals(JsonPrimitive("a b"), added.getValue("args").jsonArray.first())
    assertEquals(JsonPrimitive(true), added.getValue("env").jsonArray.first().jsonObject["sensitive"])
    store.remove(row(), row().servers.single())
    runCurrent()
    assertEquals(JsonNull, client.patch()["docs"])
    assertNotNull(command.copy(name = "t3-code").validation())
    assertNotNull(command.copy(type = Transport.Url, endpoint = "javascript:alert(1)").validation())
    store.exit()
  }

  @Test fun consolidatesAccountsButTargetsOnlyTheSelectedComputer() = runTest {
    val home = Host()
    val office = Host("Office")
    val store = AdminStore(this, flowOf(listOf(home.host, office.host)), StandardTestDispatcher(testScheduler))
    fun row() = store.state.value.last()
    fun provider() = row().providers.single()
    runCurrent()
    assertTrue(home.calls.isEmpty())
    store.open(AdminPage.Providers)
    runCurrent()
    assertEquals(2, providerAccounts(store.state.value).values.single().size)
    val other = row().copy(providers = listOf(provider().copy(workspace = "two")))
    assertEquals(2, providerAccounts(listOf(row(), other)).size)
    assertEquals(0L, AdminCodec.install(provider(), """{"driver":"codex","phase":"idle"}""").downloaded)
    store.install(row(), provider())
    runCurrent()
    assertEquals("op-1", assertIs<Setup.Install>(row().setup).operationId)
    store.cancel(row())
    runCurrent()
    assertNull(row().setup)
    assertEquals(JsonPrimitive("op-1"), office.last("provider.install.cancel")["operationId"])
    assertEquals(0, office.events.subscriptionCount.value)
    store.update(row(), provider())
    runCurrent()
    assertEquals(Json.parseToJsonElement("""{"instanceId":"work","provider":"codex"}"""), office.last("server.updateProvider"))
    store.setEnabled(row(), provider(), false)
    runCurrent()
    val instance = office.mutation().getValue("instance").jsonObject
    assertEquals(JsonPrimitive(false), instance["enabled"])
    assertEquals(JsonPrimitive(42), instance.getValue("config").jsonObject["unrecognized"])
    assertTrue("valueRedacted" in instance.getValue("environment").jsonArray.single().jsonObject)
    store.remove(row(), provider())
    runCurrent()
    assertEquals(Json.parseToJsonElement("""{"instanceId":"work","operation":"remove"}"""), office.mutation())
    assertEquals(listOf("server.getConfig"), home.calls.map { it.first })
    store.exit()
  }

  @Test fun signInAcceptsWebUrlsOnlyAndStopsOnExit() = runTest {
    val client = Host()
    val store = AdminStore(this, flowOf(listOf(client.host)), StandardTestDispatcher(testScheduler))
    fun row() = store.state.value.single()
    store.open()
    runCurrent()
    store.signIn(row(), row().providers.single())
    runCurrent()
    assertEquals("ABCD", assertIs<Setup.Auth>(row().setup).code)
    assertFails { AdminCodec.auth("work", waiting.replace("https://", "intent://")) }
    client.events.emit(waiting.replace("waiting", "succeeded"))
    runCurrent()
    assertNull(row().setup)
    store.signIn(row(), row().providers.single())
    runCurrent()
    store.exit()
    runCurrent()
    assertTrue(store.state.value.isEmpty())
    assertEquals(0, client.events.subscriptionCount.value)
  }

  @Test fun browserSignInWaitsForConsentAndForwardsTheCallbackOnlyToItsFlow() = runTest {
    val client = Host()
    val browser = """{"instanceId":"work","phase":"waiting","flowId":"browser-flow","interaction":{"type":"browser","id":"consent","url":"https://example.org/authorize","requiresConsent":true,"acceptsCallback":true}}"""
    var opened = false
    client.respond = { method ->
      when (method) {
        "server.getConfig" -> config
        "provider.auth.start" -> browser
        "provider.auth.respond" -> browser.replace("requiresConsent\":true", "requiresConsent\":false")
        "provider.auth.complete" -> browser.replace("waiting", "succeeded")
        else -> error("unexpected call")
      }
    }
    val store = AdminStore(this, flowOf(listOf(client.host)), StandardTestDispatcher(testScheduler))
    fun row() = store.state.value.single()
    store.open(AdminPage.Providers)
    runCurrent()
    store.signIn(row(), row().providers.single())
    runCurrent()
    assertEquals(JsonPrimitive("client"), client.last("provider.auth.start")["callbackMode"])
    store.accept(row()) { opened = true }
    assertFalse(opened)
    runCurrent()
    assertTrue(opened)
    assertEquals(JsonPrimitive("consent"), client.last("provider.auth.respond")["interactionId"])
    store.complete(row(), " https://example.org/callback ")
    runCurrent()
    val sent = client.last("provider.auth.complete")
    assertEquals(JsonPrimitive("browser-flow"), sent["flowId"])
    assertEquals(JsonPrimitive("https://example.org/callback"), sent["callbackUrl"])
    assertNull(row().setup)
    store.exit()
  }

  @Test fun lateMutationAndOldControlsCannotCrossPairings() = runTest {
    val old = Host()
    val current = Host()
    val hosts = MutableStateFlow(listOf(old.host))
    val store = AdminStore(this, hosts, StandardTestDispatcher(testScheduler))
    store.open()
    runCurrent()
    val previous = store.state.value.single()
    val finish = CompletableDeferred<Unit>()
    old.respond = { withContext(NonCancellable) { finish.await() }; "{}" }
    store.remove(previous, previous.servers.single())
    runCurrent()
    hosts.value = listOf(current.host.copy(owner = old.host.owner.copy(gen = 2)))
    runCurrent()
    finish.complete(Unit)
    runCurrent()
    store.remove(previous, previous.servers.single())
    runCurrent()
    assertEquals(2L, store.state.value.single().host.owner.gen)
    assertTrue(current.calls.none { it.first == "server.updateSettings" })
    val row = store.state.value.single()
    current.respond = { throw AdminFailure(AdminProblem.Denied) }
    store.remove(row, row.servers.single())
    runCurrent()
    assertEquals(AdminProblem.Denied, store.state.value.single().problem)
    assertTrue(store.state.value.single().servers.isEmpty())
    store.exit()
  }
}
