package dev.deepu.fast.core.testing

import java.util.concurrent.ConcurrentHashMap

private val resources = ConcurrentHashMap<String, String>()

actual fun readTestResource(path: String): String =
  resources.computeIfAbsent(path) {
    requireNotNull(Golden::class.java.classLoader.getResource(it)) { "missing test resource $it" }.readText(Charsets.UTF_8)
  }
