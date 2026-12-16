package dev.deepu.fast.core.runtime

import dev.deepu.fast.core.present.ComposerModel
import dev.deepu.fast.core.present.ThreadModel
import dev.deepu.fast.core.present.ThreadStatus
import kotlin.test.assertEquals
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

/**
 * The UI contract of a thread screen with no Compose: the field, `edit` when it changes, `claim` on
 * every new `unclaimed` value, `send` with the composer the button was drawn from, `presented` for
 * each model while on screen and in front, and a last `edit` before `close`.
 */
internal class ScreenScript(
  val handle: ThreadHandle,
  private val scope: CoroutineScope,
  private val recording: Boolean = true,
  var inFront: Boolean = true,
  private val onModel: (ThreadModel) -> Unit = {},
) {
  var field = ""
    private set

  var claiming = true
  var onScreen = true
  val models = ArrayList<ThreadModel>()
  private val jobs = ArrayList<Job>()

  init {
    jobs += scope.launch { handle.unclaimed.collect { if (claiming) claimNow() } }
    jobs += scope.launch {
      handle.model.collect { model ->
        onModel(model)
        if (recording) models += model
        if (onScreen && inFront) handle.presented(model)
      }
    }
  }

  fun claimNow() {
    handle.claim(field)?.let { field = it }
  }

  val model: ThreadModel
    get() = handle.model.value

  fun type(text: String) {
    if (text == field) return
    field = text
    handle.edit(text)
  }

  /** Changes the field without its edit reaching core yet, as a collector a frame behind does. */
  fun typeUndelivered(text: String) {
    field = text
  }

  fun send(shown: ComposerModel = model.composer): Boolean {
    handle.send(field, shown) ?: return false
    field = ""
    return true
  }

  fun viewport(firstRow: String, lastRow: String) = handle.viewport(firstRow, lastRow)

  fun leaveFront() {
    inFront = false
  }

  fun returnToFront() {
    inFront = true
    if (onScreen) handle.presented(model)
  }

  fun leave() {
    handle.edit(field)
    handle.close()
    for (job in jobs) job.cancel()
  }

  fun assertStatus(status: ThreadStatus) = assertEquals(status, model.status)
}
