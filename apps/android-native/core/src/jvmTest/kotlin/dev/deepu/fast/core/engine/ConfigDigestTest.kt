package dev.deepu.fast.core.engine

import dev.deepu.fast.core.EnvironmentId
import dev.deepu.fast.core.evidence.JsonTree
import dev.deepu.fast.core.facts.RouteHint
import dev.deepu.fast.core.facts.RouteKind
import dev.deepu.fast.core.fakehost.FakeWorld
import dev.deepu.fast.core.net.WireJson
import dev.deepu.fast.core.net.string
import dev.deepu.fast.core.persist.CountingDriver
import dev.deepu.fast.core.persist.UserStore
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
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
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
    assertEquals("51883560ea8e54b8", ConfigDigest.canonicalDigest(assertNotNull(JsonTree.parse(goldenRaw))))
    assertEquals("aae7c035076d7370", ConfigDigest.ofConfigJson(goldenRaw))
    assertEquals("20a7a85649452b81", ConfigDigest.ofConfigJson("""{"environment":{"serverVersion":"1"},"a":"\ud83d\ude00 \ud800 \n\u0001\udc00\""}"""), "half a surrogate pair is escaped as JSON.stringify does")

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
    assertEquals("aae7c035076d7370", ConfigDigest.ofConfigJson(withTransient.toString()))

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
    assertEquals("ec9c04f18c187849", ConfigDigest.ofConfigJson(compactWire.toString(), compact = true))
  }

  @Test
  fun cachedConfigRoundTripsOnlyForTheBuildAndHostThatWroteIt() {
    val current = CachedConfig("f7daef6c11374949", "env-1", "1.0.0", 2, true, true, 8, "build-1")
    assertEquals(current, CachedConfig.decodeJson(current.encodeJson(), "env-1", "build-1"))
    assertNull(CachedConfig.decodeJson(current.encodeJson(), "env-1", "build-2"))
    assertNull(CachedConfig.decodeJson(current.encodeJson(), "env-2", "build-1"))
    assertNull(CachedConfig.decodeJson("""{"v":2,"d":"f7daef6c11374949","e":"env-1","b":"1.0.0","m":2,"t":true,"s":true,"a":8,"f":true}""", "env-1", "build-1"))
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
    val restored = assertNotNull(core.facts.value[env])
    assertNotEquals(firstFacts.confirmedSession, restored.confirmedSession)
    assertEquals(firstFacts.copy(confirmedSession = restored.confirmedSession), restored)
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
  fun unexpectedSnapshotUnchangedConfirmsIdentityWithOneFullRead() = runTest {
    val rig = CoreRig(this)
    rig.host.onStream(SubscribeWire.CONFIG_STREAM) { stream ->
      stream.emit(JsonObject(mapOf("version" to JsonPrimitive(1), "type" to JsonPrimitive("snapshotUnchanged"))))
    }
    rig.start()
    rig.pair()
    rig.pass()
    assertEquals(1, rig.host.requestsFor(SubscribeWire.CONFIG).size)
    assertTrue(assertNotNull(rig.core.facts.value[env]).live)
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

  private fun CoreRig.configRequests() = host.requestsFor(SubscribeWire.CONFIG_STREAM)

  private fun CoreRig.lastOfferedDigest(): String? = (configRequests().last().payload["knownConfigDigest"] as? JsonPrimitive)?.content

  private fun snapshot(config: JsonObject) = JsonObject(mapOf("version" to JsonPrimitive(1), "type" to JsonPrimitive("snapshot"), "config" to config))

  @Test
  fun aCandidateThatSawAChangedConfigAndDroppedBeforeSelectionLendsNoDigest() = runTest {
    val rig = CoreRig(this)
    rig.start()
    rig.pair()
    rig.pass()
    assertEquals(FakeWorld.LABEL, rig.core.facts.value[env]?.label)

    rig.world.label = "Changed Studio"
    var dropNext = true
    rig.host.onStream(SubscribeWire.CONFIG_STREAM) { stream ->
      rig.world.subscribeConfig(stream)
      if (dropNext) {
        dropNext = false
        backgroundScope.launch {
          delay(rig.host.latencyMs)
          rig.host.killAll()
        }
      }
    }
    rig.host.killAll()
    rig.pass(30_000)

    assertFalse(dropNext)
    assertEquals("Changed Studio", rig.core.facts.value[env]?.label)
    assertTrue(rig.core.facts.value[env]!!.live)
  }

  @Test
  fun aLegacyConfigClearsTheDigestThroughARestart() = runTest {
    val rig = CoreRig(this)
    rig.start()
    rig.pair()
    rig.pass()
    assertNull(rig.lastOfferedDigest())

    rig.host.clearStream(SubscribeWire.CONFIG_STREAM)
    rig.world.label = "Legacy Studio"
    rig.host.killAll()
    rig.pass(30_000)
    assertEquals("Legacy Studio", rig.core.facts.value[env]?.label)

    rig.host.onStream(SubscribeWire.CONFIG_STREAM) { rig.world.subscribeConfig(it) }
    rig.world.label = FakeWorld.LABEL
    rig.restart()
    rig.pass()
    assertNull(rig.lastOfferedDigest())
    assertEquals(FakeWorld.LABEL, rig.core.facts.value[env]?.label)
    assertTrue(rig.core.facts.value[env]!!.live)
  }

  @Test
  fun factsThatCannotBeReadButNameTheHostLeaveNoDigest() = runTest {
    val rig = CoreRig(this)
    rig.start()
    rig.pair()
    rig.pass()
    val partial =
      JsonObject(
        mapOf(
          "environment" to JsonObject(mapOf("environmentId" to JsonPrimitive(FakeWorld.ENVIRONMENT), "label" to JsonPrimitive("Partial"), "serverVersion" to JsonPrimitive("0.9.0"), "databaseMigration" to JsonPrimitive(31))),
          "threadResumeCompletionMarker" to JsonPrimitive(true),
          "shellResumeCompletionMarker" to JsonPrimitive(true),
        )
      )
    rig.host.onStream(SubscribeWire.CONFIG_STREAM) { rig.world.subscribeConfig(it, partial) }
    rig.host.killAll()
    rig.pass(30_000)
    assertEquals(listOf(LinkStatus.Online), rig.core.environments.value.map { it.link })

    rig.restart()
    rig.pass()
    assertEquals(listOf(LinkStatus.Online), rig.core.environments.value.map { it.link })
    assertNull(rig.lastOfferedDigest())
    assertFalse(assertNotNull(rig.core.facts.value[env]).live)
  }

  @Test
  fun storedFactsThatCannotBeReadAreAskedForInFullInTheSameSession() = runTest {
    val rig = CoreRig(this)
    rig.start()
    rig.pair()
    rig.pass()
    rig.kill()
    runBlocking(Dispatchers.IO) {
      val (user, startup) = UserStore.open(CountingDriver(), rig.temp.paths.user, Dispatchers.IO)
      try {
        val owner = assertNotNull(user.registration(env)).owner
        assertTrue(user.saveFactsAndConfigCache(owner, "{\"environment\":", assertNotNull(startup.configCaches[env])))
      } finally {
        user.close()
      }
    }

    val core = T3Core(rig.platform(CoroutineScope(backgroundScope.coroutineContext + Job(backgroundScope.coroutineContext[Job]))))
    rig.core = core
    val firstFrame = CompletableDeferred<Unit>()
    core.start(firstFrame)
    rig.pass()
    assertNotNull(rig.lastOfferedDigest())
    firstFrame.complete(Unit)
    rig.pass()
    assertEquals(FakeWorld.LABEL, rig.core.facts.value[env]?.label)
    assertTrue(rig.core.facts.value[env]!!.live)
    assertEquals(1, rig.host.requestsFor(SubscribeWire.CONFIG).size)

    val before = rig.configRequests().size
    rig.host.killAll()
    rig.pass(30_000)
    assertNull((rig.configRequests()[before].payload["knownConfigDigest"] as? JsonPrimitive)?.content)
    assertEquals(FakeWorld.LABEL, rig.core.facts.value[env]?.label)
    rig.restart()
    rig.pass()
    assertNotNull(rig.lastOfferedDigest())
    assertTrue(rig.core.facts.value[env]!!.live)
  }

  @Test
  fun anAppUpdateAsksForTheFullConfig() = runTest {
    val rig = CoreRig(this)
    rig.start()
    rig.pair()
    rig.pass()
    rig.restart()
    rig.pass()
    assertNotNull(rig.lastOfferedDigest())

    rig.appBuild = "build-2"
    rig.restart()
    rig.pass()
    assertNull(rig.lastOfferedDigest())
    assertTrue(rig.core.facts.value[env]!!.live)
    rig.assertQuiet()
  }

  @Test
  fun discoveryThatSettlesAfterTheFirstSnapshotReachesTheFactsAndTheDigestTheNextLaunchOffers() = runTest {
    val rig = CoreRig(this)
    val served = "https://studio.example.ts.net"
    var settled: JsonObject? = null
    rig.host.onStream(SubscribeWire.CONFIG_STREAM) { stream ->
      val first = rig.world.config()
      rig.world.subscribeConfig(stream, first)
      backgroundScope.launch {
        delay(1_500)
        val endpoints = JsonArray(first["directEndpoints"] as JsonArray + JsonObject(mapOf("kind" to JsonPrimitive("tailnet"), "httpBaseUrl" to JsonPrimitive(served))))
        stream.emit(snapshot(JsonObject(first + ("directEndpoints" to endpoints)).also { settled = it }))
      }
    }
    rig.start()
    rig.pair()
    rig.pass(5_000)
    assertEquals(listOf(RouteHint(RouteKind.Lan, FakeWorld.ORIGIN), RouteHint(RouteKind.Tailnet, served)), rig.core.facts.value[env]?.routes)
    assertEquals(1, rig.configRequests().size)

    val known = assertNotNull(settled)
    rig.host.onStream(SubscribeWire.CONFIG_STREAM) { rig.world.subscribeConfig(it, known) }
    rig.restart()
    rig.pass()
    val offered = rig.configRequests().last()
    assertNotNull((offered.payload["knownConfigDigest"] as? JsonPrimitive)?.content)
    assertTrue("\"snapshotUnchanged\"" in rig.host.sent.last { it.requestId == offered.id && it.tag == "Chunk" }.text)
    rig.assertQuiet()
  }

  @Test
  fun aRefusedConfigStreamIsNotAWrongHost() = runTest {
    val rig = CoreRig(this)
    rig.host.onStream(SubscribeWire.CONFIG_STREAM) { stream ->
      stream.fail(JsonObject(mapOf("_tag" to JsonPrimitive("EnvironmentAuthorizationError"), "message" to JsonPrimitive("not allowed"))))
    }
    rig.start()
    rig.pair()
    rig.pass()
    assertEquals(RouteState.Unreachable, rig.core.host(env)!!.model.value.routes.single().state)
  }

  @Test
  fun anAmbiguousRefusalFallsBackForThatSessionOnly() = runTest {
    val rig = CoreRig(this)
    var refuse = true
    rig.host.onStream(SubscribeWire.CONFIG_STREAM) { stream ->
      if (refuse) stream.fail(JsonObject(mapOf("_tag" to JsonPrimitive("ServerSettingsError"), "message" to JsonPrimitive("settings unreadable"))))
      else rig.world.subscribeConfig(stream)
    }
    rig.start()
    rig.pair()
    rig.pass()
    assertEquals(listOf(LinkStatus.Online), rig.core.environments.value.map { it.link })
    assertEquals(1, rig.host.requestsFor(SubscribeWire.CONFIG).size)

    refuse = false
    rig.host.killAll()
    rig.pass(30_000)
    assertEquals(2, rig.configRequests().size)
    assertEquals(1, rig.host.requestsFor(SubscribeWire.CONFIG).size)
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
    rig.pass(rig.bounds.backgroundGraceMs + 1_000)
    val open = rig.ref(0).threadId.value
    val beforeResume = rig.host.requests.size
    rig.core.lifecycle(AppLifecycle.Foreground)
    rig.pass()
    val resumeTags = rig.host.requests.drop(beforeResume).filter { it.tag == SubscribeWire.SHELL || it.payload.string("threadId") == open }.map { it.tag }
    assertEquals(listOf(SubscribeWire.THREAD, SubscribeWire.SHELL), resumeTags)

    val beforeReconnect = rig.host.requests.size
    rig.host.killAll()
    rig.pass(30_000)
    val reconnectReqs = rig.host.requests.drop(beforeReconnect)
    val reconnectTags = reconnectReqs.filter { it.tag == SubscribeWire.SHELL || it.payload.string("threadId") == open }.map { it.tag }
    assertEquals(listOf(SubscribeWire.THREAD, SubscribeWire.SHELL), reconnectTags, "all=${reconnectReqs.map { "${it.connection}:${it.id}:${it.tag}" }}")

    screen.leave()
    rig.assertQuiet()
  }

  @Test
  fun liveSettingsAndProviderDeltasInOneLateChunkPreserveModelsAndRefreshChecks() = runTest {
    val rig = CoreRig(this)
    rig.host.onStream(SubscribeWire.CONFIG_STREAM) { stream ->
      val first = rig.world.config()
      rig.world.subscribeConfig(stream, first)
      backgroundScope.launch {
        delay(6_000)
        val codex = (first["providers"] as JsonArray).first() as JsonObject
        val delta = JsonObject(codex - "models" + ("displayName" to JsonPrimitive("Updated")))
        stream.emit(
          json("""{"version":1,"type":"providerStatusDeltas","payload":{"providers":[$delta]}}"""),
          json("""{"version":1,"type":"settingsPatched","payload":{"set":{"projectSettingsFolded":true}}}"""),
          json("""{"version":1,"type":"checkStampsUpdated","payload":{"providers":[{"instanceId":"codex","checkedAt":"now"}]}}"""),
        )
      }
    }
    rig.start()
    rig.pair()
    rig.pass(7_000)
    val facts = assertNotNull(rig.core.facts.value[env])
    assertTrue(facts.projectSettingsFolded)
    assertEquals("Updated", facts.providers.single().label)
    assertTrue(facts.providers.single().models.isNotEmpty())
    assertEquals("now", facts.providerChecks["codex"]?.checkedAt)
    assertEquals(1, rig.configRequests().size)
    rig.assertQuiet()
  }

  @Test
  fun unchangedFactsTakeFreshCheckStampsWithoutRewritingTheCatalog() = runTest {
    val rig = CoreRig(this)
    rig.start()
    rig.pair()
    rig.pass()
    val before = assertNotNull(rig.core.facts.value[env])
    fun writes() = rig.driver.stepped.count { "SET facts" in it.second || "SET config_cache" in it.second }
    val count = writes()
    rig.host.onStream(SubscribeWire.CONFIG_STREAM) { stream ->
      stream.emit(json("""{"version":1,"type":"snapshotUnchanged","providerCheckStamps":[{"instanceId":"codex","checkedAt":"now"}]}"""))
    }
    rig.restart()
    rig.pass()
    assertNotNull(rig.lastOfferedDigest())
    val after = assertNotNull(rig.core.facts.value[env])
    assertEquals(before.providers, after.providers)
    assertEquals("now", after.providerChecks["codex"]?.checkedAt)
    assertEquals(count, writes())
    rig.assertQuiet()
  }
}
