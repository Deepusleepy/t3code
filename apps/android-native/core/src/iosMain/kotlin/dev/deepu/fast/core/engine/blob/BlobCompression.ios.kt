package dev.deepu.fast.core.engine.blob

import dev.deepu.fast.core.persist.BlobFormatException

internal actual fun deflateBlobWithHeader(input: ByteArray, magic: Int, format: Int): ByteArray? = null

internal actual fun inflateBlob(input: ByteArray, offset: Int, length: Int, expectedSize: Int): ByteArray =
  throw BlobFormatException("compressed blobs are not supported on this platform")
