package dev.deepu.fast.core.runtime

import dev.deepu.fast.core.persist.OperationId
import dev.deepu.fast.core.present.ComposerModel
import dev.deepu.fast.core.present.ThreadModel
import dev.deepu.fast.core.present.ThreadStatus
import kotlin.test.assertEquals
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

internal class ScreenScript(
  val handle: ThreadHandle,
  private val scope: CoroutineScope,
  private val recording: Boolean = true,
  var inFront: Boolean = true,
  editFirst: Boolean = true,
  private val onModel: (ThreadModel) -> Unit = {},
) {
  var field = ""
    private set

  var claiming = true
  var onScreen = true
  val models = ArrayList<ThreadModel>()
  val sent = ArrayList<OperationId>()
  private val jobs = ArrayList<Job>()

  init {
    if (editFirst) handle.edit(field)
    jobs += scope.launch { handle.unclaimed.collect { if (claiming) claimNow() } }
    if (!editFirst) handle.edit(field)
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

  fun typeUndelivered(text: String) {
    field = text
  }

  fun send(shown: ComposerModel = model.composer): Boolean {
    sent += handle.send(field, shown) ?: return false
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
