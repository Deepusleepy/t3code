package dev.deepu.fast.core.engine

import dev.deepu.fast.core.EnvironmentId
import dev.deepu.fast.core.ThreadId
import dev.deepu.fast.core.auth.Credential
import dev.deepu.fast.core.auth.EnvironmentDescriptor
import dev.deepu.fast.core.auth.TokenBinding
import dev.deepu.fast.core.domain.OptIn
import dev.deepu.fast.core.domain.OptInStream
import dev.deepu.fast.core.net.Liveness
import dev.deepu.fast.core.net.WireJson
import dev.deepu.fast.core.net.bool
import dev.deepu.fast.core.net.long
import dev.deepu.fast.core.net.obj
import dev.deepu.fast.core.net.string
import dev.deepu.fast.core.runtime.MemoryPressure
import dev.deepu.fast.core.testing.HeavyThread
import dev.deepu.fast.core.testing.T1
import java.lang.management.ManagementFactory
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonObject

@kotlin.OptIn(ExperimentalCoroutinesApi::class)
class LifeResourceTest {
  private val lifecycle = Trace("lifecycle")

  @Test
  fun idleForegroundPingsDropSixFoldAndBackgroundStreamsAndPingsDropToZero() = runTest {
    val rig = EngineRig(this)
    val thread = rig.thread(lifecycle, through = 60)
    rig.start()
    val lease = rig.engine.lease(T1)
    rig.pass(2_000)
    assertEquals(Freshness.Current, lease.view.value.freshness)

    val pingsBeforeIdle = rig.host.sent.count { it.tag == "Pong" }
    rig.pass(60_000)
    val idlePings60s = rig.host.sent.count { it.tag == "Pong" } - pingsBeforeIdle
    println("life-metric idle_fg_60s: pings=$idlePings60s (before=12, ${12.0 / maxOf(1, idlePings60s)}x fewer)")
    assertTrue(idlePings60s <= 2, "60s idle foreground should send <= 2 pings, sent $idlePings60s")

    val pongsBeforeBg = rig.host.sent.count { it.tag == "Pong" }
    rig.background()
    rig.pass(100)
    assertEquals(0, thread.openStreams, "foreground thread must detach immediately on background")
    val framesBeforeBgActivity = rig.host.sent.size
    thread.happen(lifecycle.event(61))
    rig.pass(rig.bounds.backgroundGraceMs - 200)
    val bgFrames = rig.host.sent.size - framesBeforeBgActivity
    val bgPongs = rig.host.sent.count { it.tag == "Pong" } - pongsBeforeBg
    println("life-metric bg_grace_${rig.bounds.backgroundGraceMs}ms: frames=$bgFrames pongs=$bgPongs (before=60s grace, 12 pings + live stream)")
    assertEquals(0, bgFrames, "zero frames pushed while backgrounded")
    assertEquals(0, bgPongs, "zero keepalive pings sent while backgrounded")

    rig.pass(300)
    assertFalse(rig.host.connections[0].open, "socket closes at ${rig.bounds.backgroundGraceMs}ms grace (was 60000ms)")
    lease.release()
    rig.assertQuiet()
  }

  @Test
  fun offlineNetworkStopsReconnectPollingAndHandoffRecoversImmediately() = runTest {
    val rig = EngineRig(this)
    rig.host.refuseUpgrades = 503
    rig.start()
    rig.pass(100)
    val attemptsBeforeOffline = rig.host.connections.size

    rig.engine.networkChanged(false)
    rig.pass(600_000)
    val offlineAttempts = rig.host.connections.size - attemptsBeforeOffline
    println("life-metric offline_10min: connect_attempts=$offlineAttempts (before=~40)")
    assertEquals(0, offlineAttempts, "zero connect attempts while device has no network")
    assertEquals(LinkState.Offline("no network", null), rig.engine.link.value)

    rig.host.refuseUpgrades = null
    val regainedAt = testScheduler.currentTime
    rig.engine.networkChanged(true)
    rig.pass(50)
    val reconnectMs = testScheduler.currentTime - regainedAt
    println("life-metric network_regain: link=${rig.engine.link.value} within ${reconnectMs}ms (before=up to 15000ms)")
    assertEquals(LinkState.Online, rig.engine.link.value)

    val connBeforeHandoff = rig.host.connections.size
    rig.host.faults.drop { it.connection == connBeforeHandoff - 1 }
    rig.engine.networkChanged(true)
    rig.pass(rig.bounds.probeMs + 200)
    assertEquals(connBeforeHandoff + 1, rig.host.connections.size, "Wi-Fi to 5G handoff replaces dead socket immediately after probe")
    assertEquals(LinkState.Online, rig.engine.link.value)
    rig.assertQuiet()
  }

  @Test
  fun trimMemoryShedsRetainedThreadsAndMarkdownCaches() = runTest {
    val rig = EngineRig(this)
    val residents = dev.deepu.fast.core.runtime.Residents(rig.bounds) {}
    rig.residents = residents
    val snap = HeavyThread.conversation(40)
    val ids = (1..4).map { ThreadId("t-mem-$it") }
    for (id in ids) {
      val patched = WireJson.parseToJsonElement(snap.toString().replace(HeavyThread.THREAD, id.value)) as JsonObject
      rig.threads[id.value] = HostThread(id, patched)
    }
    rig.start()
    val leases = ids.map { id ->
      val lease = rig.engine.lease(id)
      rig.pass(500)
      lease.presented(lease.model.value)
      rig.pass(100)
      lease
    }
    for (lease in leases) lease.release()
    rig.pass(100)
    val beforeCount = rig.engine.owners.size
    val beforeBytes = residents.bytes
    assertEquals(4, beforeCount)
    assertTrue(beforeBytes > 0L)

    rig.engine.trimMemory(MemoryPressure.Background)
    rig.pass(100)
    val bgCount = rig.engine.owners.size
    val bgBytes = residents.bytes
    val bgMd = rig.engine.owners.sumOf { it.markdownBytes }
    println("life-metric trim_background: owners $beforeCount->$bgCount, bytes $beforeBytes->$bgBytes, mdBytes=$bgMd")
    assertEquals(1, bgCount, "Background trim keeps at most 1 retained thread")
    assertEquals(0L, bgMd, "Background trim clears retained markdown caches")

    rig.engine.trimMemory(MemoryPressure.Low)
    rig.pass(100)
    val lowCount = rig.engine.owners.size
    val lowBytes = residents.bytes
    println("life-metric trim_low: owners $bgCount->$lowCount, bytes $bgBytes->$lowBytes")
    assertEquals(0, lowCount, "Low memory trim evicts all retained threads")
    assertEquals(0L, lowBytes)

    val liveThread = rig.thread(lifecycle, through = 60)
    val open = rig.engine.lease(T1)
    rig.pass(500)
    open.presented(open.model.value)
    rig.pass(100)
    assertTrue(open.model.value.rows.isNotEmpty())
    rig.background()
    rig.pass(100)
    rig.engine.trimMemory(MemoryPressure.Low)
    rig.pass(100)
    assertEquals(0L, rig.engine.owners.sumOf { it.markdownBytes })
    rig.foreground()
    rig.pass(500)
    liveThread.happen(lifecycle.event(61))
    rig.pass(500)
    assertEquals(Freshness.Current, open.view.value.freshness)
    assertTrue(open.model.value.rows.isNotEmpty())
    open.release()
    rig.assertQuiet()
  }

  @Test
  fun serverConfigZeroDomParseEliminatesDomAllocationsAndMatchesLegacyFields() {
    val bigConfig = buildRealisticServerConfig(providerCount = 10, modelsPerProvider = 70, skillsCount = 160, commandsCount = 120)
    assertTrue(bigConfig.length > 150_000, "fixture should mirror a real host config (${bigConfig.length} B)")

    val parsed = WireSession.serverInfo(bigConfig)
    assertEquals("0.9.42", parsed.build)
    assertEquals(161, parsed.migration)
    assertTrue(parsed.threadMarker)
    assertTrue(parsed.shellMarker)
    assertEquals(4, parsed.ackWindow)

    fun legacyDomParse(text: String): ServerInfo {
      val root = WireJson.parseToJsonElement(text) as JsonObject
      val env = root.obj("environment")!!
      return ServerInfo(
        build = env.string("serverVersion")!!,
        migration = env.long("databaseMigration")?.toInt(),
        threadMarker = root.bool("threadResumeCompletionMarker") == true,
        shellMarker = root.bool("shellResumeCompletionMarker") == true,
        ackWindow = env.obj("capabilities")?.long("wsAckWindow")?.toInt(),
      )
    }

    assertEquals(legacyDomParse(bigConfig), parsed)

    val mx = ManagementFactory.getThreadMXBean() as com.sun.management.ThreadMXBean
    mx.isThreadAllocatedMemoryEnabled = true
    val tid = Thread.currentThread().id

    repeat(20) {
      legacyDomParse(bigConfig)
      WireSession.serverInfo(bigConfig)
    }

    val runs = 50
    val domAllocBefore = mx.getThreadAllocatedBytes(tid)
    val domStart = System.nanoTime()
    repeat(runs) { legacyDomParse(bigConfig) }
    val domUs = (System.nanoTime() - domStart) / 1000.0 / runs
    val domAlloc = (mx.getThreadAllocatedBytes(tid) - domAllocBefore) / runs

    val zeroAllocBefore = mx.getThreadAllocatedBytes(tid)
    val zeroStart = System.nanoTime()
    repeat(runs) { WireSession.serverInfo(bigConfig) }
    val zeroUs = (System.nanoTime() - zeroStart) / 1000.0 / runs
    val zeroAlloc = (mx.getThreadAllocatedBytes(tid) - zeroAllocBefore) / runs

    println(
      "life-metric getConfig_${bigConfig.length / 1024}KB: " +
        "DOM=%.1fus/%dB vs JsonReader=%.1fus/%dB (%.1fx faster, %.0fx less alloc)".format(
          domUs, domAlloc, zeroUs, zeroAlloc, domUs / zeroUs, domAlloc.toDouble() / maxOf(1L, zeroAlloc)
        )
    )
    assertTrue(zeroAlloc < 4_096, "Zero-DOM config parse should allocate < 4 KB, allocated $zeroAlloc B")
    assertTrue(zeroUs < domUs, "Zero-DOM config parse should be faster than DOM parse")
  }

  @Test
  fun shippedOptInsIncludeOmitIdleSubagentsAndCompactItemBodies() {
    val shell = OptInSet.shipped(OptInStream.Shell)
    val thread = OptInSet.shipped(OptInStream.Thread)
    assertTrue(OptIn.OmitIdleSubagents in shell)
    assertTrue(OptIn.CompactItemBodies in thread)
    assertTrue(SubscribeWire.shell(dev.deepu.fast.core.domain.Seq.None, shell).contains("\"omitIdleSubagents\":true"))
    assertTrue(SubscribeWire.thread(T1, dev.deepu.fast.core.domain.Seq.None, thread).contains("\"acceptCompactItemBodies\":true"))

    val server = dev.deepu.fast.core.bench.SeededT3Server(simulateHostLatency = false)
    try {
      val shellWithout = server.handleSubscribeShell(WireJson.parseToJsonElement(SubscribeWire.shell(dev.deepu.fast.core.domain.Seq.None, shell - OptIn.OmitIdleSubagents)) as JsonObject).toString().length
      val shellWith = server.handleSubscribeShell(WireJson.parseToJsonElement(SubscribeWire.shell(dev.deepu.fast.core.domain.Seq.None, shell)) as JsonObject).toString().length
      val heavyId = ThreadId("t-heavy-turn")
      val threadWithout = server.handleSubscribeThread(WireJson.parseToJsonElement(SubscribeWire.thread(heavyId, dev.deepu.fast.core.domain.Seq.None, thread - OptIn.CompactItemBodies)) as JsonObject).toString().length
      val threadWith = server.handleSubscribeThread(WireJson.parseToJsonElement(SubscribeWire.thread(heavyId, dev.deepu.fast.core.domain.Seq.None, thread)) as JsonObject).toString().length
      println(
        "life-metric optins_wire: shell(omitIdleSubagents) $shellWithout->$shellWith B (-%.1f%%); thread(acceptCompactItemBodies) $threadWithout->$threadWith B (-%.1f%%)".format(
          (shellWithout - shellWith) * 100.0 / maxOf(1, shellWithout),
          (threadWithout - threadWith) * 100.0 / maxOf(1, threadWithout),
        )
      )
      assertTrue(shellWith <= shellWithout, "omitIdleSubagents must not grow shell snapshot")
      assertTrue(threadWith < threadWithout, "acceptCompactItemBodies must shrink heavy thread snapshot ($threadWithout -> $threadWith)")
    } finally {
      server.close()
    }
  }

  @Test
  fun credentialsAndDescriptorsRoundTripWithoutKotlinxSerialization() {
    val bearer = Credential(EnvironmentId("e1"), "http://desk.local:3773", "tok-\"quoted\"\\1", TokenBinding.Bearer, listOf("operate", "settings:write"), 9_999_999L)
    val dpop = Credential(EnvironmentId("e2"), "https://host.example", "tok-2", TokenBinding.Dpop("alias-1"), emptyList(), 8_888_888L)
    assertEquals(bearer, Credential.decodeJson(Credential.encodeJson(bearer)))
    assertEquals(dpop, Credential.decodeJson(Credential.encodeJson(dpop)))
    assertEquals(listOf(bearer, dpop), Credential.decodeJsonList(Credential.encodeJsonList(listOf(bearer, dpop))))

    val descJson = """{"environmentId":"e1","label":"Desk","serverVersion":"0.9.42","orchestrationProtocolVersion":2,"capabilities":{"threadStop":true,"wsAckWindow":8,"extra":"ok"}}"""
    val desc = EnvironmentDescriptor.decodeJson(descJson)
    assertEquals("e1", desc.environmentId)
    assertTrue(desc.capability("threadStop"))
    assertEquals(8, desc.capabilityInt("wsAckWindow"))
    assertEquals(8, EnvironmentDescriptor.ackWindowOf(EnvironmentDescriptor.encodeJson(desc)))
    assertEquals(1, EnvironmentDescriptor.ackWindowOf("not json"))
    assertNotNull(desc.serverVersion)
  }

  private fun buildRealisticServerConfig(providerCount: Int, modelsPerProvider: Int, skillsCount: Int, commandsCount: Int): String =
    buildString(200_000) {
      append("{\"providers\":[")
      for (p in 0 until providerCount) {
        if (p > 0) append(',')
        append("{\"id\":\"provider-$p\",\"name\":\"Provider $p\",\"models\":[")
        for (m in 0 until modelsPerProvider) {
          if (m > 0) append(',')
          append("{\"id\":\"model-$p-$m\",\"label\":\"Model $p $m\",\"description\":\"Full capability description for model $p-$m with context windows and pricing metadata\",\"contextWindow\":200000,\"supportsVision\":true,\"supportsTools\":true}")
        }
        append("]}")
      }
      append("],\"skills\":[")
      for (s in 0 until skillsCount) {
        if (s > 0) append(',')
        append("{\"name\":\"skill-$s\",\"path\":\"/Users/dev/.claude/skills/skill-$s/SKILL.md\",\"description\":\"Detailed skill description explaining triggers, workflow steps, and constraints for skill $s.\"}")
      }
      append("],\"slashCommands\":[")
      for (c in 0 until commandsCount) {
        if (c > 0) append(',')
        append("{\"name\":\"cmd-$c\",\"summary\":\"Runs command $c with full workspace context and checks\",\"args\":[\"target\",\"mode\"]}")
      }
      append("],\"environment\":{\"serverVersion\":\"0.9.42\",\"databaseMigration\":161,\"capabilities\":{\"wsAckWindow\":4,\"threadStop\":true,\"push\":true}},\"threadResumeCompletionMarker\":true,\"shellResumeCompletionMarker\":true}")
    }
}
