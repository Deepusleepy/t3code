package dev.deepu.fast.core.testing

import java.util.concurrent.ConcurrentHashMap

private val resourceCache = ConcurrentHashMap<String, String>()

actual fun readTestResource(path: String): String =
  resourceCache.computeIfAbsent(path) {
    requireNotNull(Golden::class.java.classLoader.getResource(it)) { "missing test resource $it" }.readText(Charsets.UTF_8)
  }

actual fun <V : Any> goldenCache(): (String, () -> V) -> V {
  val cache = ConcurrentHashMap<String, V>()
  return { key, compute -> cache.computeIfAbsent(key) { compute() } }
}
