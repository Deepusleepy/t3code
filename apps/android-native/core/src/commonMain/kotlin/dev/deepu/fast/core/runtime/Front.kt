package dev.deepu.fast.core.runtime

/** Whether the app is in front. [epoch] goes up by one on every return to the front. */
internal data class Front(val inFront: Boolean, val epoch: Long)
