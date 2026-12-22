package dev.deepu.fast.core.files

/** One row of a file tree. [depth] counts the folders above it inside the workspace. */
sealed interface TreeRow {
  val key: String
  val depth: Int

  data class Entry(val entry: FileEntry, override val depth: Int, val isOpen: Boolean) : TreeRow {
    override val key: String
      get() = entry.path
  }

  /** What stands in an open [folder] in place of entries. A null [problem] with [reading] false means it is empty. */
  data class Note(val folder: String, override val depth: Int, val reading: Boolean, val problem: FileProblem?) : TreeRow {
    override val key: String
      get() = "$folder/"
  }
}

/** The tree that [folders] make when the folders in [open] are open. */
fun treeRows(folders: Map<String, Folder>, open: Set<String>): List<TreeRow> {
  val rows = ArrayList<TreeRow>()
  fun add(path: String, depth: Int) {
    val folder = folders[path]
    val entries = folder?.entries
    if (entries.isNullOrEmpty()) {
      rows += TreeRow.Note(path, depth, reading = folder == null || folder.reading, folder?.problem)
      return
    }
    for (entry in entries) {
      val isOpen = entry.isFolder && entry.path in open
      rows += TreeRow.Entry(entry, depth, isOpen)
      if (isOpen) add(entry.path, depth + 1)
    }
  }
  add("", 0)
  return rows
}

/** Why a folder that shows its entries could not be read again, so that old entries never pass for fresh ones. */
fun unreadProblem(folders: Map<String, Folder>, open: Set<String>): FileProblem? =
  (open + "").firstNotNullOfOrNull { path -> folders[path]?.takeIf { it.entries != null }?.problem }

/** Folders first, then names as people count them: case aside, and `file2` before `file10`. */
internal val FILE_ORDER: Comparator<FileEntry> =
  Comparator { a, b -> if (a.isFolder != b.isFolder) (if (a.isFolder) -1 else 1) else compareNames(a.path, b.path) }

internal fun compareNames(a: String, b: String): Int {
  var i = 0
  var j = 0
  while (i < a.length && j < b.length) {
    if (a[i].isAsciiDigit() && b[j].isAsciiDigit()) {
      while (i < a.length && a[i] == '0') i++
      while (j < b.length && b[j] == '0') j++
      val fromI = i
      val fromJ = j
      while (i < a.length && a[i].isAsciiDigit()) i++
      while (j < b.length && b[j].isAsciiDigit()) j++
      if (i - fromI != j - fromJ) return (i - fromI) - (j - fromJ)
      for (at in 0 until i - fromI) if (a[fromI + at] != b[fromJ + at]) return a[fromI + at].compareTo(b[fromJ + at])
      continue
    }
    val order = a[i].lowercaseChar().compareTo(b[j].lowercaseChar())
    if (order != 0) return order
    i++
    j++
  }
  val rest = (a.length - i) - (b.length - j)
  return if (rest != 0) rest else a.compareTo(b)
}

private fun Char.isAsciiDigit(): Boolean = this in '0'..'9'
