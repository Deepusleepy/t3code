package dev.deepu.fast.app.files

import java.io.File
import java.io.RandomAccessFile
import java.util.zip.ZipInputStream
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

internal data class ArchiveEntry(val path: String, val size: Long, val folder: Boolean)
internal data class Archive(val entries: List<ArchiveEntry>, val truncated: Boolean)

private const val MAX_ENTRIES = 500
private const val MAX_EXPANDED = 64L * 1024 * 1024

private fun archivePath(path: String): String =
  path.take(512).replace('\\', '/').split('/').filter { it.isNotBlank() && it != "." && it != ".." }
    .joinToString("/").filterNot { it.isISOControl() || it.category == CharCategory.FORMAT }.ifEmpty { "Unnamed" }

private fun entryCount(file: File): Int = RandomAccessFile(file, "r").use { input ->
  val tail = ByteArray(minOf(input.length(), 65535 + 22L).toInt())
  input.seek(input.length() - tail.size)
  input.readFully(tail)
  fun short(at: Int) = (tail[at].toInt() and 255) or ((tail[at + 1].toInt() and 255) shl 8)
  for (i in tail.size - 22 downTo 0) {
    if (short(i) == 0x4b50 && short(i + 2) == 0x0605 && i + 22 + short(i + 20) == tail.size) return short(i + 10)
  }
  error("Missing archive directory")
}

internal suspend fun readArchive(file: File): Archive {
  val count = entryCount(file)
  val entries = ArrayList<ArchiveEntry>()
  val buffer = ByteArray(16384)
  var remaining = MAX_EXPANDED
  ZipInputStream(file.inputStream().buffered()).use { zip ->
    while (entries.size < minOf(count, MAX_ENTRIES)) {
      val entry = checkNotNull(zip.nextEntry)
      val path = archivePath(entry.name)
      var size = 0L
      while (true) {
        currentCoroutineContext().ensureActive()
        val n = zip.read(buffer, 0, minOf(buffer.size.toLong(), remaining + 1).toInt())
        if (n < 0) break
        remaining -= n
        if (remaining < 0) return Archive(entries, true)
        size += n
      }
      entries.add(ArchiveEntry(path, size, entry.isDirectory))
    }
    if (count <= MAX_ENTRIES) require(zip.nextEntry == null)
  }
  return Archive(entries, count > MAX_ENTRIES)
}
