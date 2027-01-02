package dev.deepu.fast.core.attach

import dev.deepu.fast.core.EnvironmentId
import dev.deepu.fast.core.lane.Outcome
import dev.deepu.fast.core.lane.Rpc
import dev.deepu.fast.core.lane.wire.PlainRpcs
import dev.deepu.fast.core.lane.wire.UploadSlot
import dev.deepu.fast.core.runtime.Registry
import dev.deepu.fast.core.runtime.T3Core
import dev.deepu.fast.core.wire.JsonReader
import dev.deepu.fast.core.wire.JsonWriter
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first

data class AttachmentLimits(val images: Boolean, private val maxUploadBytes: Long?) {
  val fileBytes = maxUploadBytes?.takeIf { images && it > 0 }?.coerceAtMost(MAX_FILE_BYTES)

  fun acceptsFile(name: String, mime: String, bytes: Long): Boolean =
    bytes in 1..(fileBytes ?: 0) && name.length in 1..255 && name.isNotBlank() && name == name.trim() &&
      name != "." && name != ".." && name.none { it.isISOControl() || it == '/' || it == '\\' } &&
      mime.length <= 100 && MIME.matches(mime) && !mime.startsWith("image/", ignoreCase = true)

  companion object {
    const val MAX_FILE_BYTES = 50L * 1024 * 1024
    val NONE = AttachmentLimits(false, null)
    private val MIME = Regex("[a-zA-Z0-9][a-zA-Z0-9!#$&^_.+-]*/[a-zA-Z0-9][a-zA-Z0-9!#$&^_.+-]*")
  }
}

class DocumentSource(val limits: AttachmentLimits, source: ImageSource) : ImageSource by source

val LocalImage.isDocument: Boolean get() = width == 0 && height == 0 && mimeType !in ImageRules.MIME_TYPES

internal fun readAttachmentLimits(reader: JsonReader): AttachmentLimits {
  var uploads = false
  var bytes: Long? = null
  reader.fields { root ->
    if (root == "environment") reader.fields { env ->
      if (env == "capabilities") reader.fields { field ->
        when (field) {
          "attachmentUploads" -> uploads = reader.readBoolean()
          "fileAttachments" -> reader.fields { key ->
            if (key == "maxUploadBytes") bytes = reader.readLong() else reader.skipValue()
          }
          else -> reader.skipValue()
        }
      } else reader.skipValue()
    } else reader.skipValue()
  }
  return AttachmentLimits(uploads, bytes)
}

private inline fun JsonReader.fields(read: (String) -> Unit) {
  beginObject()
  while (true) read(nextKeyString() ?: break)
}

internal val attachmentConfig = Rpc(PlainRpcs.getConfig.tag, PlainRpcs.getConfig.write, ::readAttachmentLimits)

suspend fun T3Core.attachmentLimits(environment: EnvironmentId, waitForConnection: Boolean = false): AttachmentLimits {
  val registry = runtime as? Registry ?: return AttachmentLimits.NONE
  facts.value[environment]?.takeIf { it.live }?.let { live ->
    if (!live.abilities.attachments || live.abilities.fileAttachmentMaxUploadBytes != null) {
      return AttachmentLimits(live.abilities.attachments, live.abilities.fileAttachmentMaxUploadBytes)
    }
  }
  if (waitForConnection) environments.first { hosts -> hosts.any { it.id == environment } && registry.port(environment) != null }
  while (true) {
    facts.value[environment]?.takeIf { it.live }?.let { live ->
      if (!live.abilities.attachments || live.abilities.fileAttachmentMaxUploadBytes != null) {
        return AttachmentLimits(live.abilities.attachments, live.abilities.fileAttachmentMaxUploadBytes)
      }
    }
    val lane = registry.port(environment) ?: return AttachmentLimits.NONE
    val session = if (waitForConnection) lane.sessions.first { it != null } else lane.sessions.value
    when (val result = lane.callOn(session ?: return AttachmentLimits.NONE, attachmentConfig, Unit)) {
      is Outcome.Ok -> return result.value
      Outcome.Offline, Outcome.Unconfirmed -> if (!waitForConnection) return AttachmentLimits.NONE
      else -> return AttachmentLimits.NONE
    }
    delay(1000)
  }
}

internal val fileUploadSlot = Rpc<LocalImage, UploadSlot>(
  PlainRpcs.createUploadSlot.tag,
  { file, out ->
    out.append("{\"type\":\"file\",\"name\":")
    JsonWriter.quote(out, file.name)
    out.append(",\"mimeType\":")
    JsonWriter.quote(out, file.mimeType)
    out.append(",\"sizeBytes\":").append(file.sizeBytes).append('}')
  },
  UploadSlot::read,
)
