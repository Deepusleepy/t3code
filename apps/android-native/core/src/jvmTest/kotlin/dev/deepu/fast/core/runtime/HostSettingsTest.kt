package dev.deepu.fast.core.runtime

import dev.deepu.fast.core.EnvironmentId
import dev.deepu.fast.core.facts.RouteHint
import dev.deepu.fast.core.facts.RouteKind as HintKind
import dev.deepu.fast.core.fakehost.FakeWorld
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlinx.coroutines.test.runTest

class HostSettingsTest {
  private val env = EnvironmentId(FakeWorld.ENVIRONMENT)

  private fun CoreRig.shown(): Pair<String, String> = core.environments.value.single().let { it.label to it.hostLabel }

  @Test
  fun aNicknameShowsAtOnceAndOutlivesARestartAndPairingAgain() = runTest {
    val rig = CoreRig(this)
    rig.start()
    rig.pair()
    rig.pass()
    rig.core.rename(env, "  Studio \n Mac  ")
    rig.settle()
    assertEquals("Studio Mac" to FakeWorld.LABEL, rig.shown())
    rig.pass()
    rig.restart()
    rig.pass()
    assertEquals("Studio Mac" to FakeWorld.LABEL, rig.shown())
    rig.pair()
    rig.pass()
    assertEquals("Studio Mac" to FakeWorld.LABEL, rig.shown())
    rig.assertQuiet()
  }

  @Test
  fun aBlankNicknameGoesBackToTheHostsOwnLabelForGood() = runTest {
    val rig = CoreRig(this)
    rig.start()
    rig.pair()
    rig.pass()
    rig.core.rename(env, "Laptop")
    rig.pass()
    rig.core.rename(env, "   ")
    rig.settle()
    assertEquals(FakeWorld.LABEL to FakeWorld.LABEL, rig.shown())
    rig.pass()
    rig.restart()
    rig.pass()
    assertEquals(FakeWorld.LABEL to FakeWorld.LABEL, rig.shown())
    rig.assertQuiet()
  }

  @Test
  fun suggestionsAreOnlyNewAddressesThisHostCouldTake() {
    val https = HostModel(listOf(HostRoute("https://studio.example.com", RouteKind.Tunnel, paired = true)), activeOrigin = null)
    val hints =
      listOf(
        RouteHint(HintKind.Lan, "http://192.168.1.20:3773"),
        RouteHint(HintKind.Tailnet, "http://studio.tail1234.ts.net:3773/"),
        RouteHint(HintKind.Tailnet, "HTTP://Studio.tail1234.ts.net:3773"),
        RouteHint(HintKind.Lan, "https://studio.example.com/"),
        RouteHint(HintKind.Lan, "not an address"),
        RouteHint(HintKind.Lan, "http://192.168.1.20:3773/some/path"),
      )
    assertEquals(listOf("http://studio.tail1234.ts.net:3773/"), https.suggestions(hints).map { it.url })
    val lan = HostModel(listOf(HostRoute("http://192.168.1.20:3773", RouteKind.Lan, paired = true)), activeOrigin = null)
    assertEquals(listOf("http://studio.tail1234.ts.net:3773/", "https://studio.example.com/"), lan.suggestions(hints).map { it.url })
  }
}
