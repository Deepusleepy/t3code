package dev.deepu.fast.core.trace

/**
 * Zero-overhead sync lifecycle tracer for benchmarks and Android Perfetto/logcat instrumentation.
 * Production builds bind [NoopSyncTrace].
 */
interface SyncTrace {
  fun point(
    event: String,
    env: String? = null,
    thread: String? = null,
    seq: Long? = null,
    bytes: Int? = null,
    rows: Int? = null,
    mode: String? = null,
  ) {}

  fun begin(section: String) {}

  fun end(section: String) {}
}

object NoopSyncTrace : SyncTrace
