package dev.deepu.fast.core.engine

import dev.deepu.fast.core.EnvironmentId
import dev.deepu.fast.core.fakehost.FakeWorld
import dev.deepu.fast.core.net.WireJson
import dev.deepu.fast.core.runtime.AppLifecycle
import dev.deepu.fast.core.runtime.CoreRig
import dev.deepu.fast.core.runtime.LinkStatus
import dev.deepu.fast.core.runtime.RouteState
import dev.deepu.fast.core.runtime.Startup
import dev.deepu.fast.core.runtime.T3Core
import dev.deepu.fast.core.testing.Golden
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

@OptIn(ExperimentalCoroutinesApi::class)
class ConfigDigestTest {
  private val env = EnvironmentId(FakeWorld.ENVIRONMENT)

  @Test
  fun digestsMatchUpstreamServerConfigSnapshotDigestAcrossGoldenTransientAndCompactShapes() {
    val goldenRaw = Golden.text("plain/HostConfig")
    assertEquals("e1e5fbf0960b2011", ConfigDigest.canonicalJsonDigest(goldenRaw))
    assertEquals("f7daef6c11374949", ConfigDigest.ofConfigJson(goldenRaw))

    val golden = WireJson.parseToJsonElement(goldenRaw) as JsonObject
    val providers = golden["providers"] as JsonArray
    val withTransient =
      JsonObject(
        golden +
          mapOf(
            "serverTime" to JsonPrimitive("2026-12-21T00:00:00.000Z"),
            "lastEventLoopStall" to JsonObject(mapOf("durationMs" to JsonPrimitive(50), "at" to JsonPrimitive("2026-12-21T00:00:00.000Z"))),
            "environmentThemes" to JsonArray(listOf(JsonObject(mapOf("id" to JsonPrimitive("t1"))))),
            "usageLimitSources" to JsonArray(listOf(JsonObject(mapOf("id" to JsonPrimitive("u1"))))),
            "hostPressure" to JsonObject(mapOf("level" to JsonPrimitive("normal"))),
            "providers" to
              JsonArray(
                providers.map { elem ->
                  val p = elem as JsonObject
                  JsonObject(p + mapOf("checkedAt" to JsonPrimitive("2099-01-01T00:00:00.000Z"), "loadedCatalogDigest" to JsonPrimitive("ignored-loaded")))
                }
              ),
          )
      )
    assertEquals("f7daef6c11374949", ConfigDigest.ofConfigJson(withTransient.toString()))

    val optionDescriptors =
      JsonArray(
        listOf(
          JsonObject(
            mapOf(
              "id" to JsonPrimitive("reasoningEffort"),
              "label" to JsonPrimitive("Reasoning"),
              "values" to
                JsonArray(
                  listOf(
                    JsonObject(mapOf("value" to JsonPrimitive("low"), "label" to JsonPrimitive("Low"))),
                    JsonObject(mapOf("value" to JsonPrimitive("high"), "label" to JsonPrimitive("High"))),
                  )
                ),
            )
          )
        )
      )
    val compactProviders =
      JsonArray(
        providers.mapIndexed { i, elem ->
          val p = elem as JsonObject
          val models =
            JsonArray(
              (p["models"] as JsonArray).map { m ->
                JsonObject((m as JsonObject) + mapOf("capabilities" to JsonObject(mapOf("optionProfileId" to JsonPrimitive("p0")))))
              }
            )
          JsonObject(
            p +
              mapOf(
                "checkedAt" to JsonPrimitive("2026-12-21T01:02:03.000Z"),
                "slashCommands" to JsonArray(listOf(JsonObject(mapOf("name" to JsonPrimitive("review"), "description" to JsonPrimitive("Line1\nLine2\t\"quoted\"\\slash/🚀\u0001"))))),
                "skills" to JsonArray(listOf(JsonObject(mapOf("name" to JsonPrimitive("s1"), "path" to JsonPrimitive("/tmp/s1"), "enabled" to JsonPrimitive(true))))),
                "usageLimits" to JsonObject(mapOf("checkedAt" to JsonPrimitive("2026-12-21T01:02:03.000Z"), "windows" to JsonArray(emptyList()))),
                "versionAdvisory" to JsonObject(mapOf("checkedAt" to JsonPrimitive("2026-12-21T01:02:03.000Z"), "latestVersion" to JsonPrimitive("2.0.0"))),
                "models" to models,
              ) + (if (i == 0) mapOf("catalogDigest" to JsonPrimitive("cat-abc")) else emptyMap())
          )
        }
      )
    val compactWire =
      JsonObject(
        golden +
          mapOf(
            "providers" to compactProviders,
            "modelCapabilityProfiles" to JsonObject(mapOf("p0" to optionDescriptors)),
          )
      )
    assertEquals("c915d261d3589a40", ConfigDigest.ofConfigJson(compactWire.toString(), compact = true))
  }

  @Test
  fun cachedConfigSchemaRejectsLegacyEntriesAndRoundTripsCurrent() {
    val current = CachedConfig("f7daef6c11374949", "env-1", "1.0.0", 2, true, true, 8, true)
    assertEquals(current, CachedConfig.decodeJson(current.encodeJson()))
    assertNull(CachedConfig.decodeJson("""{"d":"f7daef6c11374949","e":"env-1","b":"1.0.0","m":2,"t":true,"s":true,"a":8,"f":true}"""))
    assertNull(CachedConfig.decodeJson("""{"v":1,"d":"f7daef6c11374949","e":"env-1","b":"1.0.0","m":2,"t":true,"s":true,"a":8,"f":true}"""))
  }

  @Test
  fun coldRestartSendsPersistedKnownConfigDigestReceivesSnapshotUnchangedAndWritesNothing() = runTest {
    val rig = CoreRig(this)
    rig.start()
    rig.pair()
    rig.pass()
    val firstFacts = assertNotNull(rig.core.facts.value[env])
    assertTrue(firstFacts.live)
    val firstReq = rig.host.requestsFor(SubscribeWire.CONFIG_STREAM).single()
    assertNull(firstReq.payload["knownConfigDigest"])

    fun configWrites() = synchronized(rig.driver) { rig.driver.stepped.count { "SET facts" in it.second || "SET config_cache" in it.second } }
    val writesBeforeRestart = configWrites()

    rig.kill()
    val core = T3Core(rig.platform(CoroutineScope(backgroundScope.coroutineContext + Job(backgroundScope.coroutineContext[Job]))))
    rig.core = core
    val firstFrame = CompletableDeferred<Unit>()
    core.start(firstFrame)
    rig.pass()
    assertIs<Startup.Ready>(core.startup.value)
    assertEquals(listOf(LinkStatus.Online), core.environments.value.map { it.link })
    assertNull(core.facts.value[env], "facts stay deferred until firstFrame")

    val coldReq = rig.host.requestsFor(SubscribeWire.CONFIG_STREAM).last()
    val sentDigest = assertNotNull((coldReq.payload["knownConfigDigest"] as? JsonPrimitive)?.content)
    val coldReply = rig.host.sent.last { it.requestId == coldReq.id && it.tag == "Chunk" }
    assertTrue("\"snapshotUnchanged\"" in coldReply.text, coldReply.text)

    firstFrame.complete(Unit)
    rig.pass()
    assertEquals(firstFacts, core.facts.value[env])
    assertEquals(writesBeforeRestart, configWrites())

    rig.world.label = "Updated Studio"
    rig.host.killAll()
    rig.pass(30_000)
    assertEquals("Updated Studio", core.facts.value[env]?.label)
    val afterChangeReq = rig.host.requestsFor(SubscribeWire.CONFIG_STREAM).last()
    assertEquals(sentDigest, (afterChangeReq.payload["knownConfigDigest"] as? JsonPrimitive)?.content)
    val afterChangeReply = rig.host.sent.last { it.requestId == afterChangeReq.id && it.tag == "Chunk" }
    assertTrue("\"snapshot\"" in afterChangeReply.text && "\"Updated Studio\"" in afterChangeReply.text)

    rig.host.killAll()
    rig.pass(30_000)
    val secondUnchangedReq = rig.host.requestsFor(SubscribeWire.CONFIG_STREAM).last()
    val newDigest = assertNotNull((secondUnchangedReq.payload["knownConfigDigest"] as? JsonPrimitive)?.content)
    assertNotEquals(sentDigest, newDigest)
    val secondUnchangedReply = rig.host.sent.last { it.requestId == secondUnchangedReq.id && it.tag == "Chunk" }
    assertTrue("\"snapshotUnchanged\"" in secondUnchangedReply.text)
    rig.assertQuiet()
  }

  @Test
  fun unexpectedSnapshotUnchangedWithoutSentDigestIsRejectedAsWrongHost() = runTest {
    val rig = CoreRig(this)
    rig.host.onStream(SubscribeWire.CONFIG_STREAM) { stream ->
      stream.emit(JsonObject(mapOf("version" to JsonPrimitive(1), "type" to JsonPrimitive("snapshotUnchanged"))))
    }
    rig.start()
    rig.pair()
    rig.pass()
    assertEquals(RouteState.WrongHost, rig.core.host(env)!!.model.value.routes.single().state)
    assertEquals(0, rig.host.requestsFor(SubscribeWire.SHELL).size)
  }

  @Test
  fun legacyServerWithoutSubscribeServerConfigFallsBackToServerGetConfigAndRemembersIt() = runTest {
    val rig = CoreRig(this)
    rig.host.clearStream(SubscribeWire.CONFIG_STREAM)
    rig.start()
    rig.pair()
    rig.pass()
    assertEquals(listOf(LinkStatus.Online), rig.core.environments.value.map { it.link })
    assertEquals(1, rig.host.requestsFor(SubscribeWire.CONFIG_STREAM).size)
    assertEquals(1, rig.host.requestsFor(SubscribeWire.CONFIG).size)
    assertNotNull(rig.core.facts.value[env])

    rig.host.killAll()
    rig.pass(30_000)
    assertEquals(1, rig.host.requestsFor(SubscribeWire.CONFIG_STREAM).size)
    assertEquals(2, rig.host.requestsFor(SubscribeWire.CONFIG).size)
    rig.assertQuiet()
  }

  @Test
  fun foregroundThreadSubscribesBeforeShellOnResumeFromBackgroundAndReconnect() = runTest {
    val rig = CoreRig(this)
    rig.start()
    rig.pair()
    rig.pass()
    val screen = rig.screen(rig.ref(0))
    rig.pass()

    rig.core.lifecycle(AppLifecycle.Background)
    rig.pass(2_000)
    val beforeResume = rig.host.requests.size
    rig.core.lifecycle(AppLifecycle.Foreground)
    rig.pass()
    val resumeTags = rig.host.requests.drop(beforeResume).map { it.tag }.filter { it == SubscribeWire.THREAD || it == SubscribeWire.SHELL }
    assertEquals(listOf(SubscribeWire.THREAD, SubscribeWire.SHELL), resumeTags)

    val beforeReconnect = rig.host.requests.size
    rig.host.killAll()
    rig.pass(30_000)
    val reconnectReqs = rig.host.requests.drop(beforeReconnect)
    val reconnectTags = reconnectReqs.map { it.tag }.filter { it == SubscribeWire.THREAD || it == SubscribeWire.SHELL }
    assertEquals(listOf(SubscribeWire.THREAD, SubscribeWire.SHELL), reconnectTags, "all=${reconnectReqs.map { "${it.connection}:${it.id}:${it.tag}" }}")

    screen.leave()
    rig.assertQuiet()
  }
}
