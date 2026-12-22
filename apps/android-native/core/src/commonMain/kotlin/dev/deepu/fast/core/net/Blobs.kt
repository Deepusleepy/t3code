package dev.deepu.fast.core.net

/** This device's image files, and moving them to and from a host over plain HTTP. Every path is one this interface handed out or the app wrote. Never touches the disk on the caller's thread. */
interface Blobs {
  /** POSTs the file at [path], exactly [sizeBytes] long, as [contentType]. Returns the HTTP status. Throws when no status came back. */
  suspend fun upload(url: String, contentType: String, path: String, sizeBytes: Long): Int

  /**
   * GETs [url] into a file of its own that nothing else can find, refusing more than [maxBytes]. The caller must [keep] or
   * [delete] it. Null when the host answered anything but 200. Throws when no answer came back, and leaves no file then.
   */
  suspend fun download(url: String, maxBytes: Long): String?

  /** Moves the file [download] gave at [path] into the download cache as [name] and returns where it is now, or null when it could not be moved. */
  suspend fun keep(path: String, name: String): String?

  /** [name] in the download cache, or null. */
  suspend fun cached(name: String): String?

  suspend fun exists(path: String): Boolean

  /** The bytes of the file at [path], or null when it cannot be read. */
  suspend fun read(path: String): ByteArray? = null

  /** True when no file is left at [path]. */
  suspend fun delete(path: String): Boolean

  /** Deletes every download whose name starts with [prefix]. True when none is left, false when that cannot be told. */
  suspend fun purge(prefix: String): Boolean

  /** Deletes every file of this device's own images that [keep] does not name, and every unfinished download, older than [olderThanMs]. */
  suspend fun sweep(keep: Set<String>, olderThanMs: Long)

  /** Deletes every image file, this device's own and those fetched from hosts. True when none is left, false when that cannot be told. */
  suspend fun clear(): Boolean

  companion object {
    val NONE: Blobs =
      object : Blobs {
        override suspend fun upload(url: String, contentType: String, path: String, sizeBytes: Long): Int = throw TransportUnreachable("no blob transport")

        override suspend fun download(url: String, maxBytes: Long): String? = throw TransportUnreachable("no blob transport")

        override suspend fun keep(path: String, name: String): String? = null

        override suspend fun cached(name: String): String? = null

        override suspend fun exists(path: String): Boolean = false

        override suspend fun delete(path: String): Boolean = true

        override suspend fun purge(prefix: String): Boolean = true

        override suspend fun sweep(keep: Set<String>, olderThanMs: Long) = Unit

        override suspend fun clear(): Boolean = true
      }
  }
}
