package dev.deepu.fast.core

/** One grant on one host. [gen] is never reused: it bumps on re-pair or grant change, and a forgotten host's next pairing gets a fresh one. */
data class Owner(val env: EnvironmentId, val gen: Long)
