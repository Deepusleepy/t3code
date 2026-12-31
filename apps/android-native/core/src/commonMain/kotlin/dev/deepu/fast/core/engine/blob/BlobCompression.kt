package dev.deepu.fast.core.engine.blob

internal expect fun deflateBlobWithHeader(input: ByteArray, magic: Int, format: Int): ByteArray?

internal expect fun inflateBlob(input: ByteArray, offset: Int, length: Int, expectedSize: Int): ByteArray
