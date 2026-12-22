package dev.deepu.fast.core.domain

import dev.deepu.fast.core.RunId

/** The queued message of [run] as the user is rewriting it. [dropped] are the images they took out of it, by id. */
data class QueuedEdit(val run: RunId, val text: String, val dropped: Set<String> = emptySet())
