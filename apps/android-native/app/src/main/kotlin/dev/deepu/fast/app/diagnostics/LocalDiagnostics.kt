package dev.deepu.fast.app.diagnostics

import android.content.Context
import android.os.Process
import android.os.SystemClock
import android.view.ViewGroup
import android.view.inspector.WindowInspector
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.compose.ui.platform.ComposeView
import androidx.lifecycle.findViewTreeLifecycleOwner
import androidx.lifecycle.lifecycleScope
import dev.deepu.fast.app.FastApp
import dev.deepu.fast.app.MainActivity
import dev.deepu.fast.app.R
import dev.deepu.fast.app.projects.ActionSheet
import dev.deepu.fast.app.projects.SheetButton
import dev.deepu.fast.app.theme.AppearanceState
import dev.deepu.fast.app.theme.DevicePreferences
import dev.deepu.fast.app.theme.Fast
import dev.deepu.fast.app.theme.FastThemeProvider
import dev.deepu.fast.app.ui.ButtonTone
import dev.deepu.fast.app.ui.Txt
import dev.deepu.fast.app.ui.copyToClipboard
import dev.deepu.fast.app.ui.shareText
import java.io.File
import java.lang.Thread.UncaughtExceptionHandler
import java.nio.file.Files
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardCopyOption.REPLACE_EXISTING
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.*

internal class CrashCapture(
  private val save: (Throwable) -> Unit,
  private val previous: UncaughtExceptionHandler?,
) : UncaughtExceptionHandler {
  private val saving = AtomicBoolean()

  override fun uncaughtException(thread: Thread, error: Throwable) {
    try {
      if (saving.compareAndSet(false, true)) {
        runCatching {
          val writer = Thread({ runCatching { save(error) } }, "Terce crash writer")
          writer.start()
          writer.join(500)
        }
      }
    } finally {
      previous?.uncaughtException(thread, error)
    }
  }
}

internal data class CrashReport(val generation: String, val trace: String)

internal class CrashFile(private val file: File) {
  constructor(context: Context) : this(File(context.noBackupFilesDir, "latest-crash.txt"))

  private val marker = File(file.parentFile, "${file.name}.ack")

  private fun symbol(frame: StackTraceElement): String {
    val name = frame.className
    if (name.startsWith("androidx.compose.")) return "Compose"
    if (name.startsWith("android.")) return "Android"
    if (name.length > 256 || (!name.startsWith("dev.deepu.fast.") && !obfuscated.matches(name))) return "Runtime"
    val owner = name.substringAfterLast('.')
    val method = frame.methodName
    if (!identifier.matches(owner) || !identifier.matches(method)) return "Runtime"
    return "$owner::$method"
  }

  private fun category(cause: Throwable) = when (cause) {
    is NullPointerException -> "Null pointer"
    is IllegalStateException -> "Illegal state"
    is IllegalArgumentException -> "Invalid argument"
    is IndexOutOfBoundsException -> "Index out of bounds"
    is SecurityException -> "Permission denied"
    is OutOfMemoryError -> "Out of memory"
    is java.io.IOException -> "I/O failure"
    else -> "Unhandled exception"
  }

  fun save(error: Throwable) {
    val pending = File(file.parentFile, "${file.name}.tmp")
    try {
      pending.outputStream().buffered().use { output ->
        var remaining = MAX_BYTES
        fun line(text: String): Boolean {
          val bytes = text.toByteArray()
          if (bytes.size + 1 > remaining) return false
          output.write(bytes)
          output.write('\n'.code)
          remaining -= bytes.size + 1
          return true
        }
        for (cause in generateSequence(error) { it.cause }.take(4)) {
          if (!line(category(cause))) break
          if (cause === error) line("Generation: ${UUID.randomUUID()}")
          val frames = try {
            cause.stackTrace
          } catch (_: OutOfMemoryError) {
            return@use
          }
          for (index in 0 until minOf(48, frames.size)) {
            val frame = frames[index]
            if (!line("  at ${symbol(frame)} #${frame.lineNumber}")) return@use
          }
        }
      }
      Files.move(pending.toPath(), file.toPath(), ATOMIC_MOVE, REPLACE_EXISTING)
    } finally {
      pending.delete()
    }
  }

  fun report(): CrashReport? = runCatching {
    if (file.length() !in 1L..MAX_BYTES.toLong()) return null
    val raw = file.readText().takeIf { it.isNotBlank() } ?: return null
    val id = raw.lineSequence().drop(1).firstOrNull()?.takeIf { it.startsWith("Generation: ") }
    if (id == null) CrashReport("legacy-${file.lastModified()}-${raw.hashCode()}", raw)
    else CrashReport(id.removePrefix("Generation: "), raw.replaceFirst("$id\n", ""))
  }.getOrNull()

  fun read() = report()?.trace

  fun pending() = report()?.takeUnless { saved ->
    runCatching { marker.readText() }.getOrNull() == saved.generation
  }

  fun acknowledge(report: CrashReport) {
    marker.writeText(report.generation)
  }

  fun delete() {
    Files.deleteIfExists(file.toPath())
    Files.deleteIfExists(marker.toPath())
  }

  companion object {
    const val MAX_BYTES = 16 * 1024
    private val obfuscated = Regex("""[a-z]{1,3}\.[a-zA-Z]{1,3}""")
    private val identifier = Regex("""[a-zA-Z0-9_$-]{1,128}|<init>|<clinit>""")
  }
}

internal object LocalDiagnostics {
  private var installed = false
  @Volatile var preferencesMs: Long? = null
    private set
  @Volatile var firstFrameMs: Long? = null
    private set

  private fun elapsed() = SystemClock.elapsedRealtime() - Process.getStartElapsedRealtime()

  @Synchronized
  fun preferencesLoaded() {
    if (preferencesMs == null) preferencesMs = elapsed()
  }

  @Synchronized
  fun install(app: FastApp) {
    if (installed) return
    val previous = Thread.getDefaultUncaughtExceptionHandler()
    val crash by lazy { CrashFile(app) }
    Thread.setDefaultUncaughtExceptionHandler(CrashCapture({ crash.save(it) }, previous))
    installed = true
    val awaitingFrame = !app.firstFrame.isCompleted
    app.firstFrame.invokeOnCompletion {
      if (awaitingFrame) firstFrameMs = elapsed()
      CoroutineScope(Dispatchers.IO + dev.deepu.fast.app.reportFailure).launch {
        val saved = crash.pending() ?: return@launch
        val appearance = DevicePreferences.get(app).appearance.state.value
        val report = saved.copy(trace = DiagnosticExport.summary(app, app.core) + saved.trace)
        withContext(Dispatchers.Main) {
          val activity = WindowInspector.getGlobalWindowViews().firstNotNullOfOrNull {
            it.findViewTreeLifecycleOwner() as? MainActivity
          } ?: return@withContext
          if (!activity.isFinishing && !activity.isDestroyed) prompt(activity, crash, report, appearance)
        }
      }
    }
  }

  internal fun prompt(
    activity: ComponentActivity, crash: CrashFile, report: CrashReport, appearance: AppearanceState,
    onDeleted: () -> Unit = {},
  ) {
    if (activity.isFinishing || activity.isDestroyed) return
    try {
      attach(activity, crash, report, appearance, onDeleted)
    } catch (failure: Exception) {
      android.util.Log.w("Diagnostics", "Cannot show saved report", failure)
    }
  }

  private fun attach(
    activity: ComponentActivity, crash: CrashFile, report: CrashReport, appearance: AppearanceState,
    onDeleted: () -> Unit,
  ) {
    val view = ComposeView(activity)
    var closing = false
    fun close(delete: Boolean = false) {
      if (closing) return
      closing = true
      activity.lifecycleScope.launch {
        val saved = withContext(NonCancellable + Dispatchers.IO) {
          runCatching { if (delete) crash.delete() else crash.acknowledge(report) }.isSuccess
        }
        if (!saved) {
          val message = if (delete) "Couldn’t delete the crash report" else "Couldn’t save dismissal. This report may appear again."
          Toast.makeText(activity, message, Toast.LENGTH_LONG).show()
        } else if (delete) onDeleted()
      }
      (view.parent as? ViewGroup)?.removeView(view)
    }
    view.setContent {
      FastThemeProvider(appearance = appearance) {
        ActionSheet("${activity.getString(R.string.app_name)} closed unexpectedly", { close() }) {
          Txt("A redacted report is saved on this phone. Nothing was sent. It stays here until you delete it or another crash replaces it.", Fast.type.body, Fast.colors.foreground)
          SheetButton("Copy", { copyToClipboard(activity, report.trace, sensitive = true) })
          SheetButton("Export", {
            activity.lifecycleScope.launch { shareText(activity, report.trace, "terce-crash.txt") }
          }, ButtonTone.Secondary)
          SheetButton("Delete report", { close(delete = true) }, ButtonTone.Danger)
        }
      }
    }
    try {
      activity.addContentView(view, ViewGroup.LayoutParams(0, 0))
    } catch (failure: Exception) {
      (view.parent as? ViewGroup)?.removeView(view)
      throw failure
    }
  }
}
