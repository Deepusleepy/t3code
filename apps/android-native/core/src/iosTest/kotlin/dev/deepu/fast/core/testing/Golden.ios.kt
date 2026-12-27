package dev.deepu.fast.core.testing

import kotlinx.cinterop.ExperimentalForeignApi
import platform.Foundation.NSBundle
import platform.Foundation.NSString
import platform.Foundation.NSUTF8StringEncoding
import platform.Foundation.stringWithContentsOfFile

@OptIn(ExperimentalForeignApi::class)
actual fun readTestResource(path: String): String =
  requireNotNull(NSString.stringWithContentsOfFile("${NSBundle.mainBundle.resourcePath}/$path", NSUTF8StringEncoding, null)) { "missing test resource $path" }

actual fun <V : Any> goldenCache(): (String, () -> V) -> V {
  val cache = HashMap<String, V>()
  return { key, compute -> cache.getOrPut(key, compute) }
}
