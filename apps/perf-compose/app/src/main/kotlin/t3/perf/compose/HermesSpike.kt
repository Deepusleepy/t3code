package t3.perf.compose

import android.content.Context
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.os.Process
import android.os.SystemClock
import android.view.Choreographer

/**
 * Headless-Hermes spike: what keeping the TypeScript core costs next to a native UI. When enabled
 * (`--ez hermes true`), a Hermes runtime starts on its own thread at launch, evaluates the bytecode
 * bundle (scripts/perf-compose/hermes-entry.ts: @t3tools/contracts' real Effect Schema decoders),
 * then decodes copies of the shell and thread snapshot frames the native client receives. The UI
 * never waits for it. Frame intervals on the main thread are recorded while it works.
 */
object HermesSpike {
  @Volatile var enabled = false
  private var handler: Handler? = null
  private var runtime = 0L
  private var ready = false
  private val queued = ArrayList<String>()
  private var threadFrames = 0
  private var busyFrames: FrameRecorder? = null

  /** Once per process; a later activity in the same process reuses the running runtime. */
  @Synchronized fun start(context: Context) {
    if (handler != null) return
    val thread = HandlerThread("t3-hermes", Process.THREAD_PRIORITY_DEFAULT).apply { start() }
    val h = Handler(thread.looper)
    handler = h
    FrameRecorder().also { busyFrames = it; it.start() }
    h.post { try { boot(context, h) } catch (t: Throwable) { Perf.mark("hermes-ready", "{\"error\":\"${t.javaClass.simpleName}: ${t.message?.replace("\"", "'")}\"}") } }
  }

  private fun boot(context: Context, h: Handler) {
      val sinceStart = { SystemClock.uptimeMillis() - Process.getStartUptimeMillis() }
      val t0 = SystemClock.elapsedRealtimeNanos()
      System.loadLibrary("t3perfspike")
      val loadMs = AppState.ms(t0)
      val t1 = SystemClock.elapsedRealtimeNanos()
      val bytes = context.assets.open("t3-core.hbc").use { it.readBytes() }
      val readMs = AppState.ms(t1)
      val t2 = SystemClock.elapsedRealtimeNanos()
      runtime = nativeCreate()
      val createMs = AppState.ms(t2)
      val t3 = SystemClock.elapsedRealtimeNanos()
      val error = nativeEval(runtime, bytes, "t3-core.hbc")
      val evalMs = AppState.ms(t3)
      val init = nativeCall(runtime, "__t3init", "")
      Perf.mark(
        "hermes-ready",
        """{"hbcBytes":${bytes.size},"loadLibMs":$loadMs,"readMs":$readMs,"createMs":$createMs,""" +
          """"evalMs":$evalMs,"error":${if (error == null) "null" else "\"" + error.replace("\"", "'") + "\""},""" +
          """"init":${json(init)},"heapBytes":${nativeHeapBytes(runtime)},"sinceProcessStartMs":${sinceStart()}}""",
      )
      ready = error == null
      shellCache = java.io.File(context.filesDir, "hermes-shell-frame.json")
      // With a cached shell the server sends no shell snapshot (afterSequence), so each process start
      // also decodes the last shell snapshot frame from disk, as the TS core decodes its persisted cache.
      if (ready) shellCache?.takeIf { it.exists() }?.let { decode(it.readText(), sinceStart, "cache") }
      val pending = ArrayList(queued); queued.clear()
      pending.forEach { decode(it, sinceStart, "socket") }
  }

  private var shellCache: java.io.File? = null

  /** Called on the socket thread for every frame; only snapshot frames are copied over. */
  fun onFrame(text: String) {
    if (!text.contains("\"kind\":\"snapshot\"")) return
    val h = handler ?: return
    h.post {
      val sinceStart = { SystemClock.uptimeMillis() - Process.getStartUptimeMillis() }
      if (!ready && runtime == 0L) queued += text else if (ready) decode(text, sinceStart, "socket")
    }
  }

  private fun decode(text: String, sinceStart: () -> Long, source: String) {
    val isThread = text.contains("\"projection\":")
    // A shell frame may batch the identity-roots snapshot with the first one; the JS side decodes
    // every value in the frame and counts the snapshots.
    // On a resumed subscription (afterSequence) the server still sends a roots-only shell snapshot
    // with no threads; only frames that carry thread shells count (and are cached).
    val isShell = !isThread && text.contains("\"schemaVersion\"") && text.contains("\"threads\":[{")
    if (!isThread && !isShell) return
    if (isShell && source == "socket") shellCache?.let { runCatching { it.writeText(text) } }
    val fn = if (isThread) "__t3decodeThreadFrame" else "__t3decodeShellFrame"
    val t0 = SystemClock.elapsedRealtimeNanos()
    val first = nativeCall(runtime, fn, text)
    val firstMs = AppState.ms(t0)
    val t1 = SystemClock.elapsedRealtimeNanos()
    val second = nativeCall(runtime, fn, text)
    val secondMs = AppState.ms(t1)
    val event = if (isThread) "hermes-thread-decoded" else "hermes-shell-decoded"
    if (!isShell) threadFrames++
    Perf.mark(
      event,
      """{"source":"$source","callMs":$firstMs,"result":${json(first)},"warmCallMs":$secondMs,""" +
        """"heapBytes":${nativeHeapBytes(runtime)},"sinceProcessStartMs":${sinceStart()},""" +
        """"mainFrames":${busyFrames?.summary() ?: "null"}}""",
    )
  }

  /** JS results are JSON objects; an error ("ERR: ...") is passed on as a JSON string. */
  private fun json(value: String) =
    if (value.startsWith("{")) value else "\"" + value.replace("\\", "\\\\").replace("\"", "\\\"").replace("\n", " ") + "\""

  @JvmStatic private external fun nativeCreate(): Long
  @JvmStatic private external fun nativeEval(handle: Long, bytes: ByteArray, url: String): String?
  @JvmStatic private external fun nativeCall(handle: Long, name: String, arg: String): String
  @JvmStatic private external fun nativeHeapBytes(handle: Long): Long
}

/** Main-thread frame intervals since launch, to see whether background Hermes work drops frames. */
class FrameRecorder : Choreographer.FrameCallback {
  private val intervals = ArrayList<Long>()
  private var last = 0L
  @Volatile private var frames = 0
  @Volatile private var over17 = 0
  @Volatile private var over33 = 0
  @Volatile private var maxNs = 0L

  fun start() = Handler(Looper.getMainLooper()).post { Choreographer.getInstance().postFrameCallback(this) }

  override fun doFrame(frameTimeNanos: Long) {
    if (last != 0L) {
      val d = frameTimeNanos - last
      frames++
      if (d > 17_000_000) over17++
      if (d > 33_000_000) over33++
      if (d > maxNs) maxNs = d
    }
    last = frameTimeNanos
    // Count only while something requests frames would be fairer; this records every vsync for 20 s.
    if (frames < 1200) Choreographer.getInstance().postFrameCallback(this)
  }

  fun summary() = """{"frames":$frames,"over17ms":$over17,"over33ms":$over33,"maxMs":${maxNs / 1_000_000}}"""
}
