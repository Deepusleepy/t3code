package dev.deepu.fast.app.diagnostics

import android.app.AlertDialog
import android.os.Process
import android.os.SystemClock
import android.view.inspector.WindowInspector
import androidx.activity.ComponentActivity
import androidx.lifecycle.findViewTreeLifecycleOwner
import androidx.lifecycle.lifecycleScope
import dev.deepu.fast.app.FastApp
import dev.deepu.fast.app.MainActivity
import dev.deepu.fast.app.ui.copyToClipboard
import dev.deepu.fast.app.ui.shareText
import java.io.File
import java.lang.Thread.UncaughtExceptionHandler
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.*

internal class CrashCapture(
  private val save: (Throwable) -> Unit,
  private val previous: UncaughtExceptionHandler,
) : UncaughtExceptionHandler {
  private val saving = AtomicBoolean()

  override fun uncaughtException(thread: Thread, error: Throwable) {
    try {
      if (saving.compareAndSet(false, true)) {
        runCatching {
          val writer = Thread({ runCatching { save(error) } }, "Fast crash writer")
          writer.start()
          writer.join(500)
        }
      }
    } finally {
      previous.uncaughtException(thread, error)
    }
  }
}

internal class CrashFile(private val file: File) {
  private fun symbol(frame: StackTraceElement): String {
    val name = frame.className
    if (name.startsWith("androidx.compose.")) return "Compose"
    if (name.startsWith("android.")) return "Android"
    if (!name.startsWith("dev.deepu.fast.") && !obfuscated.matches(name)) return "Runtime"
    return runCatching {
      val type = Class.forName(name, false, javaClass.classLoader)
      val owner = type.name.substringAfterLast('.')
      val method = type.declaredMethods.firstOrNull { it.name == frame.methodName }
      if (method == null) owner else "$owner::${method.name}"
    }.getOrDefault("Runtime")
  }

  private val obfuscated = Regex("""[a-z]{1,3}\.[a-zA-Z]{1,3}""")

  fun save(error: Throwable) {
    file.writeText(buildString {
      for (cause in generateSequence(error) { it.cause }.take(4)) {
        appendLine(when (cause) {
          is NullPointerException -> "Null pointer"
          is IllegalStateException -> "Illegal state"
          is IllegalArgumentException -> "Invalid argument"
          is IndexOutOfBoundsException -> "Index out of bounds"
          is SecurityException -> "Permission denied"
          is OutOfMemoryError -> "Out of memory"
          is java.io.IOException -> "I/O failure"
          else -> "Unhandled exception"
        })
        for (frame in cause.stackTrace.take(48)) {
          appendLine("  at ${symbol(frame)} #${frame.lineNumber}")
        }
      }
    })
  }

  fun read(): String? = runCatching { file.readText().takeIf { it.isNotBlank() } }.getOrNull()

  fun dismiss() {
    file.delete()
  }
}

internal object LocalDiagnostics {
  @Volatile var preferencesMs: Long? = null
    private set
  @Volatile var firstFrameMs: Long? = null
    private set

  private fun elapsed() = SystemClock.elapsedRealtime() - Process.getStartElapsedRealtime()

  @Synchronized
  fun install(app: FastApp) {
    if (preferencesMs != null) return
    preferencesMs = elapsed()
    val previous = Thread.getDefaultUncaughtExceptionHandler() ?: return
    val crash by lazy { CrashFile(File(app.noBackupFilesDir, "latest-crash.txt")) }
    Thread.setDefaultUncaughtExceptionHandler(CrashCapture({ crash.save(it) }, previous))
    app.firstFrame.invokeOnCompletion {
      firstFrameMs = elapsed()
      CoroutineScope(Dispatchers.IO).launch {
        val trace = runCatching { crash.read() }.getOrNull() ?: return@launch
        val report = DiagnosticExport.summary(app.core) + trace
        withContext(Dispatchers.Main) {
          val activity = WindowInspector.getGlobalWindowViews().firstNotNullOfOrNull {
            it.findViewTreeLifecycleOwner() as? MainActivity
          } ?: return@withContext
          if (!activity.isFinishing && !activity.isDestroyed) prompt(activity, crash, report)
        }
      }
    }
  }

  internal fun prompt(activity: ComponentActivity, crash: CrashFile, trace: String) {
    AlertDialog.Builder(activity)
      .setTitle("Fast closed unexpectedly")
      .setMessage("A redacted crash report is saved on this phone. Nothing was sent. Would you like to keep a copy?")
      .setPositiveButton("Copy") { _, _ -> copyToClipboard(activity, trace, sensitive = true) }
      .setNeutralButton("Export") { _, _ -> activity.lifecycleScope.launch { shareText(activity, trace, "fast-crash.txt") } }
      .setNegativeButton("Dismiss", null)
      .setOnDismissListener { CoroutineScope(Dispatchers.IO).launch { crash.dismiss() } }
      .show()
  }
}
