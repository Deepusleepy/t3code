package dev.deepu.fast.core.golden

import dev.deepu.fast.core.auth.EnvironmentDescriptor
import dev.deepu.fast.core.auth.AccessTokenResult
import dev.deepu.fast.core.net.FailureCause
import dev.deepu.fast.core.net.RpcFrames
import dev.deepu.fast.core.net.WireJson
import dev.deepu.fast.core.net.obj
import dev.deepu.fast.core.net.string
import dev.deepu.fast.core.testing.Golden
import dev.deepu.fast.core.wire.JsonReader
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlinx.serialization.json.JsonObject

class GoldenWireTest {
  private fun exit(name: String): Any = JsonReader(Golden.json(name)["exit"].toString()).let { RpcFrames.parseExitValue<Any>(it, onSuccess = JsonReader::readRaw, onFailure = { failed -> failed.causes.single() }) }

  @Test
  fun everyWayACallEndsDecodes() {
    assertEquals("null", exit("framing/exit-success-null"))
    assertEquals("OrchestrationV2DispatchCommandError", assertIs<FailureCause.Fail>(exit("framing/exit-typed-encoded")).tag)
    assertIs<FailureCause.Die>(exit("framing/exit-die"))
    assertEquals(FailureCause.Interrupt, exit("framing/exit-interrupt"))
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
