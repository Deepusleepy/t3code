package dev.deepu.fast.app.thread

import androidx.compose.runtime.saveable.listSaver
import dev.deepu.fast.core.domain.decodeOptions
import dev.deepu.fast.core.domain.encodeOptions
import dev.deepu.fast.core.newthread.ModelPick

internal val queuedModelSaver = listSaver<ModelPick?, String>(
  save = { if (it == null) emptyList() else listOf(it.instanceId, it.model, it.options?.encodeOptions().orEmpty()) },
  restore = { if (it.isEmpty()) null else ModelPick(it[0], it[1], decodeOptions(it[2].ifEmpty { null })) },
)
