package dev.deepu.fast.core.domain

import dev.deepu.fast.core.RunId

data class QueuedEdit(val run: RunId, val text: String, val dropped: Set<String> = emptySet())
