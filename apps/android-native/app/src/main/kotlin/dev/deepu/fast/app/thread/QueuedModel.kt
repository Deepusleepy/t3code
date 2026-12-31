package dev.deepu.fast.app.thread

import androidx.compose.runtime.saveable.listSaver
import dev.deepu.fast.core.ThreadRef
import dev.deepu.fast.core.attach.ImageRules
import dev.deepu.fast.core.domain.QueuedEdit
import dev.deepu.fast.core.domain.decodeOptions
import dev.deepu.fast.core.domain.encodeOptions
import dev.deepu.fast.core.newthread.ModelPick
import dev.deepu.fast.core.outbox.AttachmentRef
import dev.deepu.fast.core.outbox.CommandWire
import dev.deepu.fast.core.outbox.ControlCommand
import dev.deepu.fast.core.present.QueuedMessage
import dev.deepu.fast.core.sidechat.ConversationCall
import java.util.UUID
import org.json.JSONArray
import org.json.JSONObject

internal val queuedModelSaver = listSaver<ModelPick?, String>(
  save = { if (it == null) emptyList() else listOf(it.instanceId, it.model, it.options?.encodeOptions().orEmpty()) },
  restore = { if (it.isEmpty()) null else ModelPick(it[0], it[1], decodeOptions(it[2].ifEmpty { null })) },
)

internal fun QueuedMessage.modelEdit(ref: ThreadRef, edit: QueuedEdit, pick: ModelPick): ConversationCall {
  val attachments = if (images.none { it.id in edit.dropped }) null else images.filterNot { it.id in edit.dropped }.map {
    AttachmentRef(if (it.isImage) ImageRules.WIRE_TYPE else "file", it.id, it.name, it.mimeType, it.sizeBytes)
  }
  val command = ControlCommand.EditQueued(ref.threadId, run, edit.text, attachments)
  val payload = JSONObject(CommandWire.control(command, UUID.randomUUID().toString()))
  val selection = JSONObject().put("instanceId", pick.instanceId).put("model", pick.model)
  pick.options?.let { selection.put("options", JSONArray(it.encodeOptions())) }
  return ConversationCall(CommandWire.DISPATCH, payload.put("modelSelection", selection).toString())
}
