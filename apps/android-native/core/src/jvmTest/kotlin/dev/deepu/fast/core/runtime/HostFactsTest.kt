package dev.deepu.fast.core.runtime

import dev.deepu.fast.core.EnvironmentId
import dev.deepu.fast.core.domain.DemandConfig
import dev.deepu.fast.core.domain.RuntimeMode
import dev.deepu.fast.core.domain.ToolResult
import dev.deepu.fast.core.facts.HostFacts
import dev.deepu.fast.core.facts.LaunchDefaults
import dev.deepu.fast.core.facts.RouteHint
import dev.deepu.fast.core.facts.RouteKind
import dev.deepu.fast.core.fakehost.FakeWorld
import dev.deepu.fast.core.persist.CountingDriver
import dev.deepu.fast.core.persist.UserStore
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

@OptIn(ExperimentalCoroutinesApi::class)
class HostFactsTest {
  private val env = EnvironmentId(FakeWorld.ENVIRONMENT)

  private fun CoreRig.facts(): HostFacts? = core.facts.value[env]

  private fun CoreRig.storedFacts(): String? =
    runBlocking(Dispatchers.IO) {
      val user = UserStore.open(CountingDriver(), temp.paths.user, Dispatchers.IO).first
      try {
        user.facts(env)
      } finally {
        user.close()
      }
    }


  @Test
  fun profilesAndQuotaAreDemandOnlyAndNeverReachDisk() = runTest {
    val rig = CoreRig(this)
    fun json(text: String) = Json.parseToJsonElement(text) as JsonObject
    rig.world.codexCapabilities = json("""{"optionProfileId":"p1"}""")
    rig.world.modelCapabilityProfiles = json("""{"p1":[{"id":"effort","type":"select","label":"Effort","options":[{"id":"low","label":"Low","isDefault":true}]}]}""")
    rig.world.codexUsage = json("""{"checkedAt":"2026-12-15T08:00:00.000Z","account":"private","windows":[{"id":"daily","kind":"session","label":"Daily","usedPercent":23.5}]}""")
    rig.start()
    rig.pair()
    rig.pass()
    assertTrue(assertNotNull(rig.facts()).providers.first().models.first().descriptors.isEmpty())
    val stored = assertNotNull(rig.storedFacts())
    assertFalse("optionProfileId" in stored || "modelCapabilityProfiles" in stored || "optionDescriptors" in stored || "\"capabilities\":null" in stored)
    assertFalse("usageLimits" in stored || "private" in stored || "usedPercent" in stored)
    assertTrue(rig.host.requestsFor("server.getConfig").isEmpty())
    val config = assertIs<ToolResult.Ok<DemandConfig>>(rig.core.tools(env).config()).value
    val descriptor = config.facts.providers.first().models.first().descriptors.single()
    assertTrue(descriptor.isEffort)
    assertTrue(descriptor.options.single().isDefault)
    assertEquals(23.5, config.usage.getValue("codex").windows.single().usedPercent)
    assertEquals(stored, rig.storedFacts())
    rig.assertQuiet()
  }

  @Test
  fun aPairedHostsFactsComeFromTheConfigItAlreadySentWithTheShellsProjects() = runTest {
    val rig = paired()
    val facts = assertNotNull(rig.facts())
    assertTrue(facts.live)
    assertEquals(FakeWorld.LABEL, facts.label)
    assertEquals(listOf("codex" to true, "claude" to false), facts.providers.map { it.instanceId to it.usable })
    assertEquals(listOf("gpt-5.4", "gpt-5.3"), facts.providers[0].models.map { it.slug })
    assertEquals(listOf(RuntimeMode.FullAccess, RuntimeMode.ApprovalRequired), facts.providers[0].runtimeModes)
    assertEquals(LaunchDefaults("codex", "gpt-5.4", RuntimeMode.FullAccess, worktree = false), facts.defaults)
    assertEquals(setOf("Android app", "Marketing site"), facts.projects.map { it.title }.toSet())
    assertEquals(listOf(RouteHint(RouteKind.Lan, FakeWorld.ORIGIN)), facts.routes)
    assertTrue(facts.abilities.forceStop && facts.abilities.snooze && facts.abilities.attachments)
    assertFalse(facts.abilities.settle)
    assertEquals(1, rig.host.requestsFor("subscribeServerConfig").size)
    rig.assertQuiet()
  }

  @Test
  fun offlineFactsLoadAfterTheFirstFrameAndUpdateAnAlreadyOpenPicker() = runTest {
    val rig = paired()
    val before = rig.facts()!!
    rig.kill()
    rig.host.refuseUpgrades = 503
    val core = T3Core(rig.platform(CoroutineScope(backgroundScope.coroutineContext + Job(backgroundScope.coroutineContext[Job]))))
    rig.core = core
    val firstFrame = CompletableDeferred<Unit>()
    core.start(firstFrame)
    rig.settle()
    assertIs<Startup.Ready>(core.startup.value)
    assertNull(rig.facts())
    val handle = core.newThread()
    handle.edit("Shared before the first draw")
    firstFrame.complete(Unit)
    rig.settle()
    val cold = assertNotNull(rig.facts())
    assertFalse(cold.live)
    assertEquals(before.copy(live = false, confirmedSession = null), cold)
    assertEquals("Shared before the first draw", handle.model.value.text)
    assertEquals("gpt-5.4", handle.model.value.model?.model)
    handle.close()
    assertTrue(rig.host.connections.none { it.open })
    rig.host.refuseUpgrades = null
    rig.pass(30_000)
    assertEquals(before.copy(confirmedSession = rig.facts()?.confirmedSession), rig.facts())
  }

  @Test
  fun anUnchangedConfigWritesNothingAndAChangedOneIsStored() = runTest {
    val rig = paired()
    val stored = assertNotNull(rig.storedFacts())
    fun writes() = synchronized(rig.driver) { rig.driver.stepped.count { "SET facts" in it.second } }
    val before = writes()
    rig.host.killAll()
    rig.pass(30_000)
    assertEquals(2, rig.host.requestsFor("subscribeServerConfig").size)
    assertNotNull(rig.host.requestsFor("subscribeServerConfig")[1].payload["knownConfigDigest"])
    assertEquals(before, writes())
    assertEquals(stored, rig.storedFacts())
    rig.world.label = "Studio"
    rig.host.killAll()
    rig.pass(30_000)
    assertEquals("Studio", rig.facts()?.label)
    assertEquals(before + 1, writes())
    assertTrue("\"Studio\"" in rig.storedFacts()!!)
  }

  @Test
  fun forgettingAHostDropsItsFactsHereAndOnDisk() = runTest {
    val rig = paired()
    assertNotNull(rig.facts())
    rig.core.forget(env)
    rig.pass()
    assertNull(rig.facts())
    rig.restart()
    assertNull(rig.facts())
    assertNull(rig.storedFacts())
  }

  @Test
  fun aConfigTheFactsCannotReadNeverCostsTheSession() = runTest {
    val rig = CoreRig(this)
    rig.host.onStream("subscribeServerConfig") { stream ->
      stream.emit(
        JsonObject(
          mapOf(
            "version" to JsonPrimitive(1),
            "type" to JsonPrimitive("snapshot"),
            "config" to
              JsonObject(
                mapOf(
                  "environment" to JsonObject(mapOf("environmentId" to JsonPrimitive(FakeWorld.ENVIRONMENT), "serverVersion" to JsonPrimitive("0.8.0"), "databaseMigration" to JsonPrimitive(31))),
                  "threadResumeCompletionMarker" to JsonPrimitive(true),
                  "shellResumeCompletionMarker" to JsonPrimitive(true),
                )
              ),
          )
        )
      )
    }
    rig.start()
    rig.pair()
    rig.pass()
    assertEquals(listOf(LinkStatus.Online), rig.core.environments.value.map { it.link })
    assertEquals(FakeWorld.TITLES.size, rig.core.threads.value.rows.size)
    assertNull(rig.facts())
    assertEquals(1, rig.errors.size)
  }
}
