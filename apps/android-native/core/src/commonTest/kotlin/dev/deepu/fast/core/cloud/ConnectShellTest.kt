package dev.deepu.fast.core.cloud

import dev.deepu.fast.core.domain.OptInStream
import dev.deepu.fast.core.domain.Seq
import dev.deepu.fast.core.engine.OptInSet
import dev.deepu.fast.core.engine.ServerInfo
import dev.deepu.fast.core.engine.SessionLoss
import dev.deepu.fast.core.engine.SessionPort
import dev.deepu.fast.core.engine.StreamAsk
import dev.deepu.fast.core.engine.StreamEnd
import dev.deepu.fast.core.engine.StreamHandle
import dev.deepu.fast.core.engine.StreamSink
import dev.deepu.fast.core.engine.SubscribeWire
import dev.deepu.fast.core.outbox.CommandPort
import dev.deepu.fast.core.wire.JsonReader
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.runTest

@OptIn(ExperimentalCoroutinesApi::class)
class ConnectShellTest {
  private val forms = OptInSet.shipped(OptInStream.Shell)
  private val fresh = StreamAsk(SubscribeWire.SHELL, SubscribeWire.shell(Seq.None, forms))
  private val socket = Socket()

  @Test fun responseStartedWithinGraceFinishesOnceAndResumesAtItsOwnCursor() = runTest {
    val loading = CompletableDeferred<Unit>()
    val shell = ConnectShell { started ->
      loading.complete(Unit)
      delay(120)
      started()
      delay(300)
      """{"snapshotSequence":42,"eventLogId":"log","projects":[],"threads":[]}"""
    }
    val session = shell.open({ it(fresh) }) { open ->
      loading.await()
      delay(100)
      open(socket::askAhead)
      socket
    }
    val stream = session.subscribe(fresh.tag, fresh.payload, socket)
    assertTrue(socket.chunk.contains("snapshotSequence"))
    assertEquals(SubscribeWire.shell(Seq(42), forms, "log"), socket.payload)
    stream.ack()
    assertEquals(0, socket.acks)
    stream.ack()
    assertEquals(1, socket.acks)
    session.subscribe(fresh.tag, fresh.payload, socket)
    assertEquals(fresh.payload, socket.payload)
  }

  @Test fun noHeadersFallsBackThirtyMillisecondsAfterSocketOpen() = runTest {
    val shell = ConnectShell { awaitCancellation() }
    val session = shell.open({ it(fresh) }) { open ->
      delay(400)
      open(socket::askAhead)
      socket
    }
    assertEquals(430L, testScheduler.currentTime)
    assertEquals(fresh.payload, socket.payload)
    assertTrue(session === socket)
  }

  @Test fun stalledBodyYieldsToTheOpenSocketAndSubscribesWithoutASnapshot() = runTest {
    val reading = CompletableDeferred<Unit>()
    val stopped = CompletableDeferred<Unit>()
    val shell = ConnectShell { started ->
      started()
      reading.complete(Unit)
      try {
        awaitCancellation()
      } finally {
        stopped.complete(Unit)
      }
    }
    val session = shell.open({ it(fresh) }) { open ->
      reading.await()
      delay(900)
      open(socket::askAhead)
      socket
    }
    assertEquals(1400L, testScheduler.currentTime)
    assertEquals(fresh.payload, socket.payload)
    assertTrue(stopped.isCompleted)
    assertTrue(session === socket)
    session.subscribe(fresh.tag, fresh.payload, socket)
    assertEquals(fresh.payload, socket.payload)
    assertEquals("", socket.chunk)
  }

  @Test fun closingTheSocketCancelsAResponseThatAlreadyStarted() = runTest {
    val reading = CompletableDeferred<Unit>()
    val stopped = CompletableDeferred<Unit>()
    val shell = ConnectShell { started ->
      started()
      reading.complete(Unit)
      try {
        awaitCancellation()
      } finally {
        stopped.complete(Unit)
      }
    }
    shell.open({ it(fresh) }) { open ->
      reading.await()
      open(socket::askAhead)
      delay(100)
      socket.ended.complete(SessionLoss("network changed"))
      socket
    }
    assertTrue(stopped.isCompleted)
    assertEquals(100L, testScheduler.currentTime)
  }

  @Test fun resumeSkipsHttpAndPipelinesTheOriginalAsk() = runTest {
    val resume = StreamAsk(fresh.tag, SubscribeWire.shell(Seq(9), forms, "held"))
    val shell = ConnectShell { throw AssertionError("unexpected preload") }
    shell.open({ it(resume) }) { open ->
      open(socket::askAhead)
      socket
    }
    assertEquals(resume.payload, socket.payload)
    assertEquals(0L, testScheduler.currentTime)
  }

  @Test fun highRttGraceCompletesSlowPreloadAndForwardsKnownProjectIdentities() = runTest {
    val loading = CompletableDeferred<Unit>()
    val shell = ConnectShell(
      headerGraceMs = ConnectShell.HIGH_RTT_HEADER_GRACE_MS,
      bodyGraceMs = ConnectShell.HIGH_RTT_BODY_GRACE_MS,
    ) { started ->
      loading.complete(Unit)
      delay(400)
      started()
      delay(1_500)
      """{"snapshotSequence":77,"eventLogId":"log-7","projectIdentities":"ident-hash","projects":[],"threads":[]}"""
    }
    val session = shell.open({ it(fresh) }) { open ->
      loading.await()
      delay(100)
      open(socket::askAhead)
      socket
    }
    session.subscribe(fresh.tag, fresh.payload, socket)
    assertTrue(socket.chunk.contains("\"snapshotSequence\":77"))
    assertEquals(SubscribeWire.shell(Seq(77), forms, "log-7", knownProjectIdentities = "ident-hash"), socket.payload)
  }

  private class Socket : SessionPort, StreamHandle, StreamSink {
    var payload = ""
    var chunk = ""
    var acks = 0
    override val info = CompletableDeferred(ServerInfo("1", null, true, true, 1))
    override val ended = CompletableDeferred<SessionLoss>()
    override val commands = CommandPort { error("unused") }
    override val heardAtMs = 0L
    override fun askAhead(ask: StreamAsk) { payload = ask.payload }
    override fun subscribe(tag: String, payload: String, sink: StreamSink): StreamHandle {
      this.payload = payload
      return this
    }
    override fun chunk(text: String, start: Int, end: Int) { chunk = text.substring(start, end) }
    override fun ended(end: StreamEnd) = Unit
    override fun ack() { acks++ }
    override fun caughtUp() = Unit
    override fun cancel() = Unit
    override suspend fun <T> call(tag: String, payload: String, read: (JsonReader) -> T): T = error("unused")
    override fun probe() = CompletableDeferred(true)
    override fun close() = Unit
  }
}
