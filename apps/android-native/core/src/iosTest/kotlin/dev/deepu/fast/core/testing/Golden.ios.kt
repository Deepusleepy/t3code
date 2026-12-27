package dev.deepu.fast.core.testing

import kotlinx.cinterop.ExperimentalForeignApi
import platform.Foundation.NSBundle
import platform.Foundation.NSString
import platform.Foundation.NSUTF8StringEncoding
import platform.Foundation.stringWithContentsOfFile

@OptIn(ExperimentalForeignApi::class)
actual fun readTestResource(path: String): String =
  requireNotNull(NSString.stringWithContentsOfFile("${NSBundle.mainBundle.resourcePath}/$path", NSUTF8StringEncoding, null)) { "missing test resource $path" }

internal actual fun <K : Any, V : Any> goldenCache(): MutableMap<K, V> = HashMap()
