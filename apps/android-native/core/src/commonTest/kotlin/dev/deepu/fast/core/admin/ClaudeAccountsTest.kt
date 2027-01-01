package dev.deepu.fast.core.admin

import dev.deepu.fast.core.EnvironmentId
import dev.deepu.fast.core.Owner
import kotlin.test.*
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.test.*

@OptIn(ExperimentalCoroutinesApi::class)
class ClaudeAccountsTest {
  private val config = """
    {"settings":{"defaultModelSelection":{"instanceId":"claudeAgent","model":"sonnet","options":{"effort":"high"}},
      "providerInstances":{"claudeAgent_work":{"driver":"claudeAgent","displayName":"Work","config":{"homePath":"~/.work"}}}},
     "providers":[
       {"instanceId":"claudeAgent","driver":"claudeAgent","auth":{"status":"authenticated","canLogout":false},"setup":{"canAuthenticate":true}},
       {"instanceId":"claudeAgent_work","driver":"claudeAgent","enabled":true,"installed":true,
        "auth":{"status":"authenticated","email":"work@example.org"},"setup":{"canAuthenticate":true},"models":[{"slug":"opus","isDefault":true},{"slug":"sonnet"}]},
       {"instanceId":"codex","driver":"codex"}]}
  """.trimIndent()
  private val host = AdminHost(Owner(EnvironmentId("home"), 1), "Home", null, true, canWriteSettings = true)
  private val row = AdminCodec.config(host, config, AdminPage.Providers)

  @Test fun scopesFollowTheAdminOperationAndSettingsPatch() {
    val manage = listOf("providers:manage")
    assertEquals(manage, adminScopes("provider.auth.logout", "{}"))
    assertEquals(manage, adminScopes("provider.mcpSignIn.complete", "{}"))
    assertEquals(manage, adminScopes("server.updateSettings", assertNotNull(row.createClaudeAccount("Home", "dir"))))
    assertEquals(listOf("settings:write"), adminScopes("server.updateSettings",
      assertNotNull(row.switchClaudeDefault(row.claudeAccounts.last()))))
    assertEquals(listOf("orchestration:read"), adminScopes("subscribeServerConfig", "{}"))
    assertEquals(listOf("access:write"), adminScopes("peerLinks.answerRequest", "{}"))
    assertEquals(listOf("access:write", "orchestration:read"), adminScopes("peerLinks.pairLink", """{"access":"read-only"}"""))
  }

  @Test fun createUsesAnUnusedClaudeInstanceAndNoOtherSettings() {
    val input = assertNotNull(row.createClaudeAccount(" Work ", " ~/.two ")).fields()
    assertEquals("{}", input["patch"])
    val mutation = input.child("providerInstanceMutation")
    assertEquals("create", mutation.text("operation"))
    assertEquals("claudeAgent_work_2", mutation.text("instanceId"))
    assertEquals("~/.two", mutation.child("instance").child("config").text("homePath"))
    assertNull(row.createClaudeAccount("Work", " "))
    assertNull(row.copy(claude = ClaudeSettings(allowed = false)).createClaudeAccount("Home", "dir"))
  }

  @Test fun switchKeepsSupportedModelAndHonorsHostPermissionsAndLocks() {
    assertEquals(2, row.claudeAccounts.size)
    val work = row.claudeAccounts.last()
    val selection = assertNotNull(row.switchClaudeDefault(work)).fields().child("patch").child("defaultModelSelection")
    assertEquals("claudeAgent_work", selection.text("instanceId"))
    assertEquals("sonnet", selection.text("model"))
    assertEquals("high", selection.child("options").text("effort"))
    assertNull(row.copy(host = host.copy(canWriteSettings = false)).switchClaudeDefault(work))
    assertNull(row.copy(claude = ClaudeSettings(locked = listOf("defaultModelSelection.model"))).switchClaudeDefault(work))
    assertFalse(row.claudeAccounts.first().supportsClaudeLogout)
    assertTrue(work.supportsClaudeLogout)
  }

  @Test fun logoutRefusesAReplacedAccountEvenWhenTheConfigStillLooksCurrent() = runTest {
    val calls = mutableListOf<String>()
    val connection = object : AdminConnection {
      override suspend fun call(method: String, payload: String): String {
        calls += method
        return when (method) {
          "server.getConfig" -> config
          "server.refreshProviders" -> {
            assertEquals("claudeAgent_work", payload.fields().text("instanceId"))
            config.replace("work@example.org", "other@example.org")
          }
          else -> fail(method)
        }
      }
      override fun subscribe(method: String, payload: String) = emptyFlow<String>()
    }
    val live = host.copy(connection = connection, canOperate = false)
    val store = AdminStore(this, flowOf(listOf(live)), StandardTestDispatcher(testScheduler))
    store.open(AdminPage.Providers)
    runCurrent()
    val current = store.state.value.single()
    store.logoutClaudeAccount(current, current.claudeAccounts.last())
    runCurrent()
    assertTrue("server.refreshProviders" in calls)
    assertFalse("provider.auth.logout" in calls)
    assertEquals(AdminProblem.Unconfirmed, store.state.value.single().problem)
    store.exit()
  }

  @Test fun logoutTargetsOneInstanceAndNeverReplaysAnUnconfirmedCall() = runTest {
    var count = 0
    val connection = object : AdminConnection {
      override suspend fun call(method: String, payload: String): String {
        if (method == "server.getConfig" || method == "server.refreshProviders") return config
        assertEquals("provider.auth.logout", method)
        assertEquals("""{"instanceId":"claudeAgent_work"}""", payload)
        count++
        throw AdminFailure(AdminProblem.Unconfirmed)
      }
      override fun subscribe(method: String, payload: String) = emptyFlow<String>()
    }
    val store = AdminStore(this, flowOf(listOf(host.copy(connection = connection))), StandardTestDispatcher(testScheduler))
    store.open(AdminPage.Providers)
    runCurrent()
    repeat(2) {
      val current = store.state.value.single()
      store.logoutClaudeAccount(current, current.claudeAccounts.last())
      runCurrent()
    }
    assertEquals(1, count)
    assertEquals(AdminProblem.Unconfirmed, store.state.value.single().problem)
    store.exit()
  }
}
