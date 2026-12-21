package dev.deepu.fast.core.lane

import dev.deepu.fast.core.wire.JsonReader

/** One request and reply the host understands: its method tag, how the payload is written, how the success value is read. */
internal open class Rpc<P, R>(val tag: String, val write: (P, StringBuilder) -> Unit, val read: (JsonReader) -> R) {
  fun encode(payload: P): String = StringBuilder(128).also { write(payload, it) }.toString()
}

/** An [Rpc] whose payload carries a command id the host deduplicates, so the same payload may be sent again after a lost reply. */
internal class CommandRpc<P, R>(tag: String, write: (P, StringBuilder) -> Unit, read: (JsonReader) -> R) : Rpc<P, R>(tag, write, read)

internal val NO_PAYLOAD: (Unit, StringBuilder) -> Unit = { _, out -> out.append("{}") }
