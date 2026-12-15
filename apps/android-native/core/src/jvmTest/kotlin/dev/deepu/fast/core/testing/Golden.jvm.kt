package dev.deepu.fast.core.testing

actual fun readTestResource(path: String): String =
  requireNotNull(Golden::class.java.classLoader.getResource(path)) { "missing test resource $path" }.readText(Charsets.UTF_8)
