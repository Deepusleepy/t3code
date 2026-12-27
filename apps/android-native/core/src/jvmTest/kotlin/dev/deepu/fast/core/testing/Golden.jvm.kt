package dev.deepu.fast.core.testing

import java.util.concurrent.ConcurrentHashMap

actual fun readTestResource(path: String): String =
  requireNotNull(Golden::class.java.classLoader.getResource(path)) { "missing test resource $path" }.readText(Charsets.UTF_8)

internal actual fun <K : Any, V : Any> goldenCache(): MutableMap<K, V> = ConcurrentHashMap()
