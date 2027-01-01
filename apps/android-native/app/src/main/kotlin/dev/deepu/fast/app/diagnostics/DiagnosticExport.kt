package dev.deepu.fast.app.diagnostics

import android.content.Context
import android.os.Build
import dev.deepu.fast.app.BuildConfig
import dev.deepu.fast.app.R
import dev.deepu.fast.core.actions.ActionFailure
import dev.deepu.fast.core.actions.ActionPhase
import dev.deepu.fast.core.auth.PairFailure
import dev.deepu.fast.core.runtime.LinkStatus
import dev.deepu.fast.core.runtime.T3Core

internal object DiagnosticExport {
  private val version = Regex("""v?\d{1,4}\.\d{1,4}\.\d{1,6}(?:-(?:alpha|beta|rc)\d{0,3})?""")
  private val model = Regex("""Pixel [0-9]{1,2}a?(?: Pro| Fold| XL){0,2}|Pixel (?:Fold|Tablet)|SM-[A-Z][0-9]{3}[A-Z0-9]{0,3}|(?:CPH|RMX|XT)[0-9]{4}(?:-\d{1,2})?|[0-9]{5,8}[A-Z]{1,5}""")
  private val pairing = ArrayDeque<PairFailure>()

  fun record(failure: PairFailure) = synchronized(pairing) {
    if (pairing.size == 5) pairing.removeFirst()
    pairing.addLast(failure)
  }

  fun summary(context: Context, core: T3Core): String {
    val facts = core.facts.value
    return render(
      Build.MODEL, Build.VERSION.SDK_INT,
      core.environments.value.map { it.link to facts[it.id]?.serverVersion },
      core.actions.value.actions.mapNotNull { (it.phase as? ActionPhase.Failed)?.reason },
      synchronized(pairing) { pairing.toList() },
      LocalDiagnostics.preferencesMs, LocalDiagnostics.firstFrameMs, context.getString(R.string.product_name),
    )
  }

  internal fun render(
    device: String,
    api: Int,
    computers: List<Pair<LinkStatus, String?>>,
    failures: List<ActionFailure>,
    pairingFailures: List<PairFailure>,
    preferencesMs: Long?,
    firstFrameMs: Long?,
    productName: String,
  ): String = buildString {
    val channel = when {
      BuildConfig.APPLICATION_ID.endsWith(".beta") -> "beta"
      BuildConfig.DEBUG -> "debug"
      else -> "release"
    }
    appendLine("$productName ${BuildConfig.VERSION_NAME} (${BuildConfig.VERSION_CODE}) · $channel")
    appendLine("Android API $api · ${device.takeIf(model::matches) ?: "model withheld"}")
    appendLine("Computers: ${computers.size}")
    computers.forEachIndexed { index, (state, server) ->
      val status = when (state) {
        LinkStatus.Online -> "connected"
        LinkStatus.Offline -> "offline"
        LinkStatus.Connecting -> "connecting"
        LinkStatus.NeedsPairing -> "needs pairing"
        LinkStatus.Failed -> "failed"
      }
      appendLine("  ${index + 1} · $status · T3 Code ${server?.takeIf(version::matches) ?: "unknown"}")
    }
    val codes = pairingFailures.takeLast(5).map { "PAIR_${it.name.uppercase()}" } +
      failures.takeLast(5).map { "ACTION_${it.name.uppercase()}" }
    appendLine("Recent errors: ${codes.joinToString().ifEmpty { "none" }}")
    appendLine("Startup · preferences: ${timing(preferencesMs)} · first frame: ${timing(firstFrameMs)}")
  }

  private fun timing(ms: Long?) = ms?.let { "$it ms" } ?: "unavailable"
}
