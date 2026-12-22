package dev.deepu.fast.core.newthread

import dev.deepu.fast.core.ThreadId
import dev.deepu.fast.core.domain.Seq
import dev.deepu.fast.core.domain.ThreadState
import dev.deepu.fast.core.lane.Rpc
import dev.deepu.fast.core.lane.wire.LaunchThread
import dev.deepu.fast.core.lane.wire.PlainRpcs
import dev.deepu.fast.core.wire.JsonReader
import dev.deepu.fast.core.wire.KeyTable
import dev.deepu.fast.core.wire.ThreadStreamCodec
import dev.deepu.fast.core.wire.readMembers

/** The host's answer to a launch: the thread it made, and that thread's first state when the host sent one this build can read. */
internal class LaunchReply(val threadId: ThreadId, val first: ThreadState?, val unreadable: RuntimeException?) {
  private object Keys : KeyTable("LaunchedReply") {
    val threadId = key("threadId")
    val resumed = key("resumed")
    val sequence = key("sequence")
    val projection = key("projection")
  }

  companion object {
    val rpc = Rpc(PlainRpcs.launchThread.tag, LaunchThread::write, ::read)

    fun read(r: JsonReader): LaunchReply {
      var threadId: ThreadId? = null
      var resumed: Boolean? = null
      var sequence: Long? = null
      var start = -1
      var end = -1
      r.readMembers(Keys) { key ->
        when (key) {
          Keys.threadId -> threadId = ThreadId(r.readString())
          Keys.resumed -> resumed = r.readBoolean()
          Keys.sequence -> sequence = if (r.readNull()) null else r.readLong()
          Keys.projection -> {
            if (r.isObject()) {
              start = r.pos
              r.skipValue()
              end = r.pos
            } else {
              r.skipValue()
            }
          }
          else -> r.skipValue()
        }
      }
      val id = threadId ?: r.fail("missing Launched.threadId")
      resumed ?: r.fail("missing Launched.resumed")
      if (start < 0 || end <= start) return LaunchReply(id, null, null)
      return try {
        LaunchReply(id, ThreadStreamCodec(id).decodeProjection(r.text, start, end, sequence?.let(::Seq) ?: Seq.None), null)
      } catch (failure: RuntimeException) {
        LaunchReply(id, null, failure)
      }
    }
  }
}
