package dev.deepu.fast.app.diagnostics

import android.os.Process
import android.os.SystemClock
import android.view.ViewGroup
import android.view.inspector.WindowInspector
import androidx.activity.ComponentActivity
import androidx.compose.ui.platform.ComposeView
import androidx.lifecycle.findViewTreeLifecycleOwner
import androidx.lifecycle.lifecycleScope
import dev.deepu.fast.app.FastApp
import dev.deepu.fast.app.MainActivity
import dev.deepu.fast.app.projects.ActionSheet
import dev.deepu.fast.app.projects.SheetButton
import dev.deepu.fast.app.settings.AppearanceState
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
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first

internal class CrashCapture(
  private val save: (Throwable) -> Unit,
  private val previous: UncaughtExceptionHandler?,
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
      previous?.uncaughtException(thread, error)
    }
  }
}

internal class CrashFile(private val file: File) {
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

  fun read(): String? = runCatching {
    if (file.length() !in 1L..MAX_BYTES.toLong()) null else file.readText().takeIf { it.isNotBlank() }
  }.getOrNull()

  fun delete() {
    file.delete()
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
    val crash by lazy { CrashFile(File(app.noBackupFilesDir, "latest-crash.txt")) }
    Thread.setDefaultUncaughtExceptionHandler(CrashCapture({ crash.save(it) }, previous))
    installed = true
    val awaitingFrame = !app.firstFrame.isCompleted
    app.firstFrame.invokeOnCompletion {
      if (awaitingFrame) firstFrameMs = elapsed()
      CoroutineScope(Dispatchers.IO).launch {
        val trace = runCatching { crash.read() }.getOrNull() ?: return@launch
        val appearance = app.preferences.filterNotNull().first().appearance.state.value
        val report = DiagnosticExport.summary(app.core) + trace
        withContext(Dispatchers.Main) {
          val activity = WindowInspector.getGlobalWindowViews().firstNotNullOfOrNull {
            it.findViewTreeLifecycleOwner() as? MainActivity
          } ?: return@withContext
          if (!activity.isFinishing && !activity.isDestroyed) prompt(activity, crash, report, appearance)
        }
      }
    }
  }

  internal fun prompt(activity: ComponentActivity, crash: CrashFile, trace: String, appearance: AppearanceState) {
    val view = ComposeView(activity)
    fun close() {
      (view.parent as? ViewGroup)?.removeView(view)
    }
    view.setContent {
      FastThemeProvider(appearance = appearance) {
        ActionSheet("Fast closed unexpectedly", ::close) {
          Txt("A redacted report is saved on this phone. Nothing was sent. It stays here until you delete it or another crash replaces it.", Fast.type.body, Fast.colors.foreground)
          SheetButton("Copy", { copyToClipboard(activity, trace, sensitive = true) })
          SheetButton("Export", {
            activity.lifecycleScope.launch { shareText(activity, trace, "fast-crash.txt") }
          }, ButtonTone.Secondary)
          SheetButton("Delete report", {
            activity.lifecycleScope.launch(Dispatchers.IO) { crash.delete() }
            close()
          }, ButtonTone.Danger)
        }
      }
    }
    activity.addContentView(view, ViewGroup.LayoutParams(0, 0))
  }
}
