package dev.deepu.fast.core.sync

import dev.deepu.fast.core.ConnectionStatus
import dev.deepu.fast.core.EnvironmentId
import dev.deepu.fast.core.auth.BearerAuthorizer
import dev.deepu.fast.core.auth.Credential
import dev.deepu.fast.core.auth.TokenBinding
import dev.deepu.fast.core.testing.FakeSockets
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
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
    withTimeout(5_000) { link.session.first { it != null && it.isOpen } }

    assertEquals(listOf(true, true), listOf(first, second).map { it.url.startsWith("ws://192.168.1.5:3774/ws") })
    assertFalse(first.open)
    immediate.cancel()
  }

  @Test
  fun pausingDuringBackoffGoesOfflineAtOnceAndResumeConnects() = runBlocking {
    val refuse = AtomicBoolean(true)
    val refused = CompletableDeferred<Unit>()
    val sockets = FakeSockets(refuseWith = { if (refuse.get()) 503.also { refused.complete(Unit) } else null })
    val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    val link = EnvironmentLink(scope, sockets, { credential }, BearerAuthorizer, { System.nanoTime() / 1_000_000 }, backoff = Backoff(initialMs = 600_000, maxMs = 600_000))

    link.start()
    withTimeout(5_000) { refused.await() }
    link.pause()
    withTimeout(5_000) { link.status.first { it == ConnectionStatus.Offline } }

    refuse.set(false)
    link.resume(maxQuietMs = Long.MAX_VALUE)
    withTimeout(5_000) { link.status.first { it == ConnectionStatus.Connected } }
    scope.cancel()
  }
}
