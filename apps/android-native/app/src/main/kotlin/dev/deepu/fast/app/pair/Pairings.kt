package dev.deepu.fast.app.pair

import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.foundation.text.input.clearText
import androidx.compose.foundation.text.input.setTextAndPlaceCursorAtEnd
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import dev.deepu.fast.app.diagnostics.DiagnosticExport
import dev.deepu.fast.core.auth.Origin
import dev.deepu.fast.core.auth.PairFailure
import dev.deepu.fast.core.auth.PairingLinks
import dev.deepu.fast.core.auth.PairingParse
import dev.deepu.fast.core.auth.PairingTarget
import dev.deepu.fast.core.runtime.PairResult
import dev.deepu.fast.core.runtime.T3Core
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

@Stable
class Pairings(private val core: T3Core, private val scope: CoroutineScope) {
  val address by lazy(LazyThreadSafetyMode.NONE) { TextFieldState() }
  val code by lazy(LazyThreadSafetyMode.NONE) { TextFieldState() }

  var scanning by mutableStateOf(false)

  var typing by mutableStateOf(false)

  var source by mutableStateOf<Source?>(null)
    private set

  var error by mutableStateOf<String?>(null)
    private set

  var attempt by mutableStateOf<PairingTarget?>(null)
    private set

  var outcome by mutableStateOf<PairResult?>(null)
    private set

  var unreachable by mutableStateOf(false)
    private set

  var confirmation by mutableStateOf<PairingTarget?>(null)
    private set

  private var knownOrigin: Origin? = null
  private var codeOrigin: Origin? = null

  private var pairing: Job? = null

  val isSettled: Boolean
    get() = attempt == null && outcome == null

  val isBlank: Boolean
    get() = address.text.isEmpty() && code.text.isEmpty() && error == null

  enum class Source { Link, Scan }

  fun begin(knownAddress: String = "") {
    if (attempt != null) return
    clear()
    address.setTextAndPlaceCursorAtEnd(knownAddress)
    knownOrigin = Origin.parse(knownAddress)
    typing = knownAddress.isNotEmpty()
  }

  fun offer(link: String, from: Source): Boolean {
    clear()
    return when (val parsed = PairingLinks.parse(link)) {
      is PairingParse.Ok -> {
        address.setTextAndPlaceCursorAtEnd(parsed.target.origin.value)
        replaceCode(parsed.target)
        source = from
        true
      }
      is PairingParse.Invalid -> {
        error = parsed.reason.pairingCopy()
        false
      }
    }
  }

  internal fun replaceCode(target: PairingTarget) {
    code.setTextAndPlaceCursorAtEnd(target.code)
    codeOrigin = target.origin
  }

  fun pair() = submit(null)

  fun confirm(target: PairingTarget) {
    if (target == confirmation) submit(target)
  }

  fun edit() {
    confirmation = null
    typing = true
  }

  private fun submit(confirmed: PairingTarget?) {
    if (attempt != null) return
    confirmation = null
    unreachable = false
    val target =
      when (val parsed = typed()) {
        is PairingParse.Ok -> parsed.target
        is PairingParse.Invalid -> {
          error = parsed.reason.pairingCopy()
          return
        }
      }
    error = null
    val changedHost = knownOrigin != null && knownOrigin != target.origin
    val redirectedCode = codeOrigin != null && codeOrigin != target.origin
    if ((changedHost || redirectedCode) && confirmed != target) {
      confirmation = target
      return
    }
    codeOrigin = target.origin
    outcome = null
    attempt = target
    pairing = scope.launch {
      val result =
        try {
          when (val response = core.pair(target)) {
            is PairResult.Failed -> response.forPhone().also { DiagnosticExport.record(it.reason) }
            is PairResult.Paired -> response
          }
        } catch (_: CancellationException) {
          null
        }
      val untouched = (typed() as? PairingParse.Ok)?.target == target
      attempt = null
      when (result) {
        is PairResult.Paired -> if (untouched) clear()
        is PairResult.Failed -> if (untouched) {
          unreachable = result.reason == PairFailure.Unreachable
          error = result.message
          if (unreachable) typing = false
        }
        null -> if (untouched) error = "Pairing was cancelled. If this code no longer works, make a new one on the computer."
      }
      outcome = result
    }
  }

  fun cancel() {
    pairing?.cancel()
  }

  fun outcomeSeen() {
    outcome = null
  }

  fun leave() {
    if (attempt == null) clear()
  }

  private fun typed(): PairingParse = PairingLinks.parse(address.text.toString(), code.text.toString())

  private fun clear() {
    address.clearText()
    code.clearText()
    scanning = false
    typing = false
    source = null
    knownOrigin = null
    codeOrigin = null
    confirmation = null
    unreachable = false
    error = null
  }
}

internal fun String.pairingCopy() = replace(Regex("\\bhosts?\\b", RegexOption.IGNORE_CASE)) {
  when (it.value) {
    "Host" -> "Computer"
    "hosts" -> "computers"
    else -> "computer"
  }
}

internal fun PairResult.Failed.forPhone(): PairResult.Failed {
  val incompatible = reason == PairFailure.ProtocolMismatch || message == "Not a compatible host"
  val detail = when {
    incompatible -> "Update your computer to T3 Code 0.1.16+ and create a new link in Settings → Sharing & access."
    reason == PairFailure.CodeRejected -> "This code was rejected. Create a new link on your computer and try again."
    else -> message.pairingCopy()
  }
  return copy(reason = if (incompatible) PairFailure.ProtocolMismatch else reason, message = detail)
}
