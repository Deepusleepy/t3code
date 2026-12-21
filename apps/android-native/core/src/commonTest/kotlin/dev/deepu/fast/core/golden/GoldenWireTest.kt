package dev.deepu.fast.core.golden

import dev.deepu.fast.core.auth.EnvironmentDescriptor
import dev.deepu.fast.core.auth.AccessTokenResult
import dev.deepu.fast.core.net.ExitResult
import dev.deepu.fast.core.net.FailureCause
import dev.deepu.fast.core.net.RpcFrames
import dev.deepu.fast.core.net.ServerFrame
import dev.deepu.fast.core.net.WireJson
import dev.deepu.fast.core.net.obj
import dev.deepu.fast.core.net.string
import dev.deepu.fast.core.testing.Golden
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject

class GoldenWireTest {
  @Test
  fun everyServerFixtureParsesAsFrames() {
    val serverFrames = Golden.manifest().filter { it.string("direction") == "server" }
    for (entry in serverFrames) {
      val name = entry.string("name")!!
      val trace = (dev.deepu.fast.core.net.WireJson.parseToJsonElement(Golden.text(name)) as? JsonObject)?.get("chunks") as? kotlinx.serialization.json.JsonArray
      val frames = trace?.flatMap { RpcFrames.parse(it.toString()) } ?: RpcFrames.parse(Golden.text(name))
      assertTrue(frames.isNotEmpty(), entry.string("name"))
      assertTrue(frames.none { it is ServerFrame.Unknown }, entry.string("name"))
    }
    assertTrue(serverFrames.size > 100)
  }

  @Test
  fun framingVariantsDecode() {
    assertIs<ServerFrame.Ping>(RpcFrames.parse(Golden.text("framing/ping")).single())
    assertIs<ServerFrame.Eof>(RpcFrames.parse(Golden.text("framing/eof")).single())
    val array = RpcFrames.parse(Golden.text("framing/envelope-array"))
    assertEquals(2, array.size)
    assertIs<ServerFrame.Pong>(array[0])
    assertEquals("6", (array[1] as ServerFrame.Chunk).requestId)
    val nullExit = RpcFrames.parse(Golden.text("framing/exit-success-null")).single() as ServerFrame.Exit
    assertEquals("null", (nullExit.result as ExitResult.Success).raw)
    val typed = RpcFrames.parse(Golden.text("framing/exit-typed-encoded")).single() as ServerFrame.Exit
    val fail = (typed.result as ExitResult.Failure).causes.single() as FailureCause.Fail
    assertEquals("OrchestrationV2DispatchCommandError", fail.tag)
    val die = RpcFrames.parse(Golden.text("framing/exit-die")).single() as ServerFrame.Exit
    assertIs<FailureCause.Die>((die.result as ExitResult.Failure).causes.single())
    val interrupt = RpcFrames.parse(Golden.text("framing/exit-interrupt")).single() as ServerFrame.Exit
    assertIs<FailureCause.Interrupt>((interrupt.result as ExitResult.Failure).causes.single())
    assertIs<ServerFrame.Defect>(RpcFrames.parse(Golden.text("framing/defect")).single())
  }

  @Test
  fun escapedTextAndSurrogatesSurviveDecoding() {
    val chunk = RpcFrames.parse(Golden.text("framing/chunk-escaped-text")).single() as ServerFrame.Chunk
    val values = WireJson.parseToJsonElement(chunk.valuesRaw) as kotlinx.serialization.json.JsonArray
    val first = (values[0] as JsonObject).string("chunk")!!
    assertTrue(first.contains("\"") && first.contains("\\") && first.contains("😀") && first.contains("漢字"))
    assertEquals(first.length.toLong(), (values[1] as JsonObject)["offset"].toString().toLong())
  }

  @Test
  fun clientRequestsMatchOurEncoder() {
    val expected = Golden.json("detail/request-bounded")
    val ours = WireJson.parseToJsonElement(RpcFrames.request(expected.string("id")!!, expected.string("tag")!!, expected.obj("payload")!!.toString())) as JsonObject
    assertEquals(expected, ours)
  }

  @Test
  fun discoveryAndTokenDecode() {
    val descriptor = EnvironmentDescriptor.decodeJson(Golden.text("auth/descriptor"))
    assertEquals(2, descriptor.orchestrationProtocolVersion)
    assertTrue(descriptor.capability("threadStop"))
    val legacy = EnvironmentDescriptor.decodeJson(Golden.text("auth/descriptor-legacy"))
    assertEquals(1, legacy.orchestrationProtocolVersion)
    assertFalse(legacy.capability("threadStop"))
    assertTrue(descriptor.capability("accessTokenRenewal"))
    val dpop = AccessTokenResult.decodeJson(Golden.text("auth/token-dpop"))
    assertEquals("DPoP", dpop.tokenType)
    assertEquals(3600, dpop.expiresInSeconds)
    val bearer = AccessTokenResult.decodeJson(Golden.text("auth/token-bearer"))
    assertEquals("Bearer", bearer.tokenType)
    assertEquals(2_592_000, bearer.expiresInSeconds)
  }
}
