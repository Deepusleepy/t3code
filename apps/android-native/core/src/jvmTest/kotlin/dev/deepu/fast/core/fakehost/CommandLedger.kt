package dev.deepu.fast.core.fakehost

import dev.deepu.fast.core.net.string
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/**
 * The host side of `orchestration.dispatchCommand`, as upstream's orchestrator keeps receipts: a
 * command id commits once and a repeat replays its stored sequence, a repeat for another thread is
 * a conflict, and a rejected id stays rejected.
 */
class CommandLedger(host: FakeHost, private val script: (ClientRequest) -> Reply? = { null }) {
  private class Receipt(val thread: String, val sequence: Int?, val rejection: String?)

  private val receipts = LinkedHashMap<String, Receipt>()
  val committed = LinkedHashMap<String, JsonObject>()

  init {
    host.onCall(DISPATCH) { request -> dispatch(request) }
  }

  fun texts(): List<String?> = committed.values.filter { it.string("type") == "message.dispatch" }.map { it.string("text") }

  fun kinds(): List<String?> = committed.values.map { it.string("text") ?: it.string("type") }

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
    val sequence = committed.size
    receipts[commandId] = Receipt(thread, sequence, null)
    return success(sequence)
  }

  private fun success(sequence: Int) = Reply.Success(JsonObject(mapOf("sequence" to JsonPrimitive(sequence))))

  companion object {
    const val DISPATCH = "orchestration.dispatchCommand"

    fun refusal(request: ClientRequest): Reply.Fail =
      Reply.Fail(HostWire.dispatchFailure(request.payload.string("commandId")!!, request.payload.string("type")!!, "OrchestratorCommandRejectedError"))
  }
}
