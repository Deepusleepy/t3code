package dev.deepu.fast.app.pair

import dev.deepu.fast.core.runtime.PairResult
import dev.deepu.fast.core.runtime.T3Core
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.async

class Pairings(private val core: T3Core, private val scope: CoroutineScope) {
  private val attempts = HashMap<String, Deferred<PairResult>>()

  fun start(key: String, link: String) {
    attempts.getOrPut(key) { scope.async { core.pair(link) } }
  }

  fun running(key: String): Deferred<PairResult>? = attempts[key]

  fun consume(key: String) {
    attempts.remove(key)
  }
}
