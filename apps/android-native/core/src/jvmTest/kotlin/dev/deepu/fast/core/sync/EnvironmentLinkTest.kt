package dev.deepu.fast.core.sync

import dev.deepu.fast.core.EnvironmentId
import dev.deepu.fast.core.auth.BearerAuthorizer
import dev.deepu.fast.core.auth.Credential
import dev.deepu.fast.core.auth.TokenBinding
import dev.deepu.fast.core.testing.FakeSockets
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout

class EnvironmentLinkTest {
  private val credential = Credential(EnvironmentId("env1"), "http://192.168.1.5:3774", "ACCESS", TokenBinding.Bearer, emptyList(), Long.MAX_VALUE)

  @Test
  fun connectsAndReconnectsWhenItsLoopStartsBeforeStartReturns() = runBlocking {
    val sockets = FakeSockets()
    val immediate = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
    val link = EnvironmentLink(immediate, sockets, { credential }, BearerAuthorizer, { System.nanoTime() / 1_000_000 })

    link.start()
    val first = withTimeout(5_000) { sockets.connections.receive() }
    link.restart()
    val second = withTimeout(5_000) { sockets.connections.receive() }

    assertEquals(listOf(true, true), listOf(first, second).map { it.url.startsWith("ws://192.168.1.5:3774/ws") })
    link.stop()
    immediate.cancel()
  }
}
