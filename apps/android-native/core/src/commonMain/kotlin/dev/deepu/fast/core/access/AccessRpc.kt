package dev.deepu.fast.core.access

import dev.deepu.fast.core.engine.SessionPort
import dev.deepu.fast.core.engine.StreamEnd
import dev.deepu.fast.core.engine.StreamSink
import dev.deepu.fast.core.engine.WireSession
import dev.deepu.fast.core.wire.JsonReader
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow

interface AccessRpc {
  suspend fun call(method: String, payload: String): String
  fun events(): Flow<String>
}

fun SessionPort.accessRpc(): AccessRpc = object : AccessRpc {
  override suspend fun call(method: String, payload: String): String {
    info.await()
    return this@accessRpc.call(method, payload, JsonReader::readRaw)
  }

  override fun events() = flow {
    info.await()
    val chunks = Channel<JsonReader>(WireSession.MAX_ACK_WINDOW * 2)
    val handle = subscribe("subscribeAuthAccess", "{}", object : StreamSink {
      override fun chunk(text: String, start: Int, end: Int) {
        if (chunks.trySend(JsonReader(text, start, end)).isFailure) chunks.close(IllegalStateException())
      }

      override fun ended(end: StreamEnd) {
        chunks.close()
      }
    })
    try {
      var first = true
      for (chunk in chunks) {
        chunk.beginArray()
        while (chunk.nextElement()) emit(chunk.readRaw())
        chunk.expectEnd()
        if (first) handle.caughtUp()
        first = false
        handle.ack()
      }
    } finally {
      handle.cancel()
      chunks.cancel()
    }
  }
}
