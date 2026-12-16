package dev.deepu.fast.app.ui

import androidx.compose.runtime.Composable
import androidx.compose.runtime.NonRestartableComposable
import androidx.compose.runtime.staticCompositionLocalOf

class CompositionCounts {
  private val counts = HashMap<String, Int>()

  operator fun get(name: String): Int = synchronized(counts) { counts[name] ?: 0 }

  fun add(name: String) = synchronized(counts) { counts[name] = (counts[name] ?: 0) + 1 }
}

val LocalCompositionCountsForTests = staticCompositionLocalOf<CompositionCounts?> { null }

@Composable
@NonRestartableComposable
fun countComposition(name: String) {
  LocalCompositionCountsForTests.current?.add(name)
}
