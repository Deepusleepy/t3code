package dev.deepu.fast.core.newthread

import dev.deepu.fast.core.EnvironmentId
import dev.deepu.fast.core.domain.Project
import dev.deepu.fast.core.present.ProjectCheckout
import dev.deepu.fast.core.present.ProjectRef
import dev.deepu.fast.core.present.resolvedCheckout
import dev.deepu.fast.core.wire.JsonReader
import dev.deepu.fast.core.wire.WireFault
import dev.deepu.fast.core.wire.stringOrSkipped

private data class Repository(val key: String?, val name: String?, val root: String?)

private fun JsonReader.identity(allowOrigin: Boolean): Repository {
  var key: String? = null
  var display: String? = null
  var name: String? = null
  var root: String? = null
  var origin: Repository? = null
  beginObject()
  while (true) {
    when (nextKeyString() ?: break) {
      "canonicalKey" -> key = stringOrSkipped()?.trim()?.takeIf { it.isNotEmpty() && '\u0000' !in it }
      "displayName" -> display = stringOrSkipped()
      "name" -> name = stringOrSkipped()
      "rootPath" -> root = stringOrSkipped()
      "origin" -> if (allowOrigin && isObject()) origin = identity(false) else skipValue()
      else -> skipValue()
    }
  }
  return if (origin?.key != null) Repository(origin.key, origin.name ?: origin.key, root)
  else Repository(key, display ?: name, root)
}

private fun repository(text: String): Repository? = try {
  val reader = JsonReader(text)
  reader.identity(true).also { reader.expectEnd() }
} catch (_: WireFault) {
  null
}

private fun String.windowsPath() = startsWith("\\\\") || startsWith("//") && indexOf('/', 2) in 3 until lastIndex ||
  length >= 3 && this[0].isLetter() && this[1] == ':' && (this[2] == '\\' || this[2] == '/')

private fun String.normalized(windows: Boolean): String {
  val path = if (windows) trim().replace('\\', '/') else trim()
  return path.trimEnd('/').ifEmpty { if (path.startsWith('/')) "/" else "" }
}

private fun relativeFolder(path: String, rootPath: String?, windows: Boolean): String? {
  if (rootPath.isNullOrBlank() || path.isEmpty()) return null
  val root = rootPath.normalized(windows)
  if (windows && root.startsWith("//") && root.indexOf('/', 2) < 3) return null
  if (path.equals(root, ignoreCase = windows)) return ""
  val prefix = if (root == "/") root else "$root/"
  return if (path.startsWith(prefix, ignoreCase = windows)) path.substring(prefix.length) else null
}

fun Project.checkout(environmentId: EnvironmentId, scratchRoot: String? = null, pinned: Boolean = false): ProjectCheckout {
  val repo = repositoryIdentity?.let { repository(it.text) }
  val windows = workspaceRoot.trim().windowsPath()
  val path = workspaceRoot.normalized(windows)
  return ProjectCheckout(
    ref = ProjectRef(environmentId, id),
    title = title,
    updatedAtMs = updatedAt.orElse(createdAt).epochMs,
    canonicalKey = repo?.key,
    repositoryName = repo?.name,
    relativeFolder = relativeFolder(path, repo?.root, windows),
    windows = windows,
    workspacePath = if (windows) path.lowercase() else path,
    isScratch = path.isEmpty() || !scratchRoot.isNullOrBlank() && path.equals(scratchRoot.normalized(windows), ignoreCase = windows),
    archived = archivedAt.isPresent,
    pinned = pinned,
  )
}

fun matchDraftProject(
  source: ProjectCheckout,
  target: EnvironmentId,
  projects: List<ProjectCheckout>,
  disabledEnvironmentIds: Set<String> = emptySet(),
): ProjectCheckout? {
  if (target.value in disabledEnvironmentIds) return null
  var folded: ProjectCheckout? = null
  var sameRepo: ProjectCheckout? = null
  var sameTitle: ProjectCheckout? = null
  val registrations = projects.groupBy { it.physicalKey }
  val current = registrations[source.physicalKey]?.resolvedCheckout() ?: source
  val title = current.title.trim()
  for (aliases in registrations.values) {
    if (aliases.first().ref.environmentId != target) continue
    val candidate = aliases.resolvedCheckout()
    if (candidate.archived || candidate.isScratch != current.isScratch) continue
    if (current.isScratch || candidate.ref == current.ref) return candidate
    if (current.canonicalKey != null && candidate.canonicalKey == current.canonicalKey) {
      val folder = current.relativeFolder
      if (folder != null && folder == candidate.relativeFolder) return candidate
      if (folded == null && folder != null && (current.windows || candidate.windows) && folder.equals(candidate.relativeFolder, ignoreCase = true)) folded = candidate
      if (sameRepo == null) sameRepo = candidate
    }
    if (sameTitle == null && title.isNotEmpty() && title.equals(candidate.title.trim(), ignoreCase = true)) sameTitle = candidate
  }
  return folded ?: sameRepo ?: sameTitle
}
