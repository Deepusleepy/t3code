package dev.deepu.fast.core.fakehost

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/**
 * The host side of `orchestration.dispatchCommand`, as upstream's orchestrator keeps receipts: a
 * command id commits once and a repeat replays its stored sequence, a repeat for another thread is
 * a conflict, and a rejected id stays rejected.
 */
class CommandLedger(host: FakeHost, private val script: (ClientRequest) -> Reply? = { null }) {
  private class Receipt(val thread: String, val sequence: Long?, val rejection: String?)

  private val receipts = LinkedHashMap<String, Receipt>()
  val committed = LinkedHashMap<String, JsonObject>()

  /** The sequence an accepted command answers with. Without it, the count of commands committed so far. */
  @Volatile var stamp: (() -> Long)? = null

  init {
    host.onCall(DISPATCH) { request -> dispatch(request) }
  }

  fun texts(): List<String?> = committed.values.filter { it.string("type") == "message.dispatch" }.map { it.string("text") }

  fun kinds(): List<String?> = committed.values.map { it.string("text") ?: it.string("type") }

  /** The host's reply to an answer whose request is no longer pending. The id stays rejected. */
  fun refuseAnswered(request: ClientRequest): Reply.Fail = refuseWhilePlanning(request, "Runtime request ${request.payload.string("requestId")} is resolved.")

  /** The host's reply when it finds a reason against a command while it plans it. Only a repeat of the id says that nothing happened, and gives [detail]. */
  fun refuseWhilePlanning(request: ClientRequest, detail: String): Reply.Fail {
    val commandId = request.payload.string("commandId")!!
    receipts[commandId] = Receipt(request.payload.string("threadId")!!, null, detail)
    return Reply.Fail(HostWire.dispatchFailure(commandId, request.payload.string("type")!!, "OrchestratorDispatchError", "Failed to dispatch orchestration V2 command"))
  }

  private fun dispatch(request: ClientRequest): Reply {
    val command = request.payload
    val commandId = command.string("commandId")!!
    val type = command.string("type")!!
    val thread = command.string("threadId")!!
    val receipt = receipts[commandId]
    if (receipt != null) {
      return when {
        receipt.rejection != null -> Reply.Fail(HostWire.dispatchFailure(commandId, type, "OrchestratorCommandPreviouslyRejectedError", "Command $commandId was previously rejected: ${receipt.rejection}"))
        receipt.thread != thread -> Reply.Fail(HostWire.dispatchFailure(commandId, type, "OrchestratorCommandIdConflictError"))
        else -> success(receipt.sequence!!)
      }
    }
    val scripted = script(request)
    if (scripted is Reply.Fail && (scripted.error["cause"] as? JsonObject)?.string("name") == "OrchestratorCommandRejectedError") {
      receipts[commandId] = Receipt(thread, null, "rejected")
    }
    if (scripted != null) return scripted
    committed[commandId] = command
    val sequence = stamp?.invoke() ?: committed.size.toLong()
    receipts[commandId] = Receipt(thread, sequence, null)
    return success(sequence)
  }

  private fun success(sequence: Long) = Reply.Success(JsonObject(mapOf("sequence" to JsonPrimitive(sequence))))

  companion object {
    const val DISPATCH = "orchestration.dispatchCommand"

    fun refusal(request: ClientRequest, detail: String = "Command rejected"): Reply.Fail =
      Reply.Fail(HostWire.dispatchFailure(request.payload.string("commandId")!!, request.payload.string("type")!!, "OrchestratorCommandRejectedError", detail))
  }
}
