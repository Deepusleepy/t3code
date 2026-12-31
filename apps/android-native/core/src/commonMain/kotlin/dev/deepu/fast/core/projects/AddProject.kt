package dev.deepu.fast.core.projects

import dev.deepu.fast.core.ProjectId
import dev.deepu.fast.core.wire.JsonWriter.quote
import kotlin.random.Random
import kotlin.time.Clock
import kotlin.time.ExperimentalTime

private val forgejoReserved = setOf("explore", "notifications", "org", "repo", "user", "-")
private val sourceRefs = setOf("branch", "tag", "commit")
private val dotNames = setOf(".", "..")
private val shorthand = Regex("""[A-Za-z0-9](?:[A-Za-z0-9_-]{0,37}[A-Za-z0-9-])?/[A-Za-z0-9_.-]+""")
private val command = Regex("""(?:git|gh\s+repo)\s+clone\s+([^\s"'&;|]+)""")
private val remote = Regex("""(https?|ssh|git)://((?:[\w.-]+@)?[\w.-]+(?::\d+)?)/(.+)""")
private val scp = Regex("""[\w.-]+@[\w.-]+:([^/].*)""")
private val githubPage = Regex("tree|blob|blame|raw|pulls?|stack|issues|commits?|compare|releases|tags|branches|actions|runs|discussions|wiki|labels|milestones?|projects|packages|pkgs|queue|deployments|rules|settings|security|insights|pulse|graphs|network|activity|forks?|stargazers|watchers|custom-properties|attestations|edit|new|upload|delete|search|find|community|contribute|contributors|codespaces")
private val forgejoPage = Regex("src|raw|media|blame|find|archive|rss|atom|search|commits?|graph|issues|pulls|compare|releases|tags|branches|labels|milestones?|activity|actions|projects|packages|forks|stars|watchers|settings|wiki")
private val forbiddenOwner = Regex("orgs|organizations|enterprises|settings|marketplace|sponsors|apps|topics|collections|users|pulls|issues")

fun normalizeCloneUrl(input: String): String? {
  val typed = input.trim()
  val value = command.matchEntire(typed)?.groupValues?.get(1) ?: typed
  if (value.length !in 1..4096 || value.any { it.isWhitespace() || it.isISOControl() || it in "\\|\"'<>" }) return null
  if (shorthand.matches(value) && (typed == value || typed.startsWith("gh"))) {
    if (value.substringAfter('/').removeSuffix(".git").trim('.').isEmpty()) return null
    return "https://github.com/" + value.removeSuffix(".git") + ".git"
  }
  val match = remote.matchEntire(value)
  val path = match?.groupValues?.get(3) ?: scp.matchEntire(value)?.groupValues?.get(1) ?: return null
  val parts = path.substringBefore('?').substringBefore('#').trimEnd('/').split('/')
  if (parts.any { it.isBlank() || it == "." || it == ".." } || parts.last() == ".git") return null
  if (match == null || !value.startsWith("http")) return value
  val (_, authority) = match.destructured
  if ('@' in authority) return null
  val host = authority.substringBefore(':').lowercase()
  val github = "github" in host.split('.') || host.endsWith(".ghe.com")
  val rootForge = host == "codeberg.org" || host == "gitea.com"
  if (github || rootForge) {
    if (parts.size < 2 || github && forbiddenOwner.matches(parts.first())) return null
    if (rootForge && (parts.first() in forgejoReserved || parts[1] == "-")) return null
    if (parts[1] == ".git") return null
    if (parts.size > 2 && !(if (github) githubPage else forgejoPage).matches(parts[2])) return null
    return value.substringBefore("://") + "://" + authority + "/" + parts.take(2).joinToString("/")
  }
  if (!parts.last().endsWith(".git") && host.split('.').any { it == "forgejo" || it == "gitea" }) {
    val index = (2 until parts.size - 2).find { parts[it] == "src" && parts[it + 1] in sourceRefs }
    if (index != null) return value.substringBefore("://") + "://" + authority + "/" + parts.take(index).joinToString("/")
  }
  return value
}

private val drive = Regex("""[A-Za-z]:[\\/].*""")

private fun String.windowsPath() = drive.matches(this) || startsWith("\\\\") || startsWith("//")

fun validHostPath(path: String, machine: AdminMachine? = null): Boolean {
  val value = path.trim()
  if (value.length !in 1..4096 || value.any { it.isISOControl() } || value.split('/', '\\').any { it in dotNames }) return false
  if (value.startsWith("~/")) return true
  val windows = value.windowsPath()
  if (!windows && !value.startsWith('/')) return false
  val root = machine?.homeDirectory ?: machine?.scratch ?: return true
  return when {
    root.windowsPath() -> windows
    root.startsWith('/') -> !windows
    else -> true
  }
}

fun folderName(path: String) = path.trim().trimEnd('/', '\\').substringAfterLast('/').substringAfterLast('\\')

fun cloneDestination(folder: String, url: String): String {
  val name = folderName(url.substringBefore('?').substringBefore('#')).substringAfterLast(':').removeSuffix(".git")
  val base = folder.trim()
  val windows = '\\' in base || drive.matches(base)
  if (folderName(base).equals(name, windows)) return base
  return base.trimEnd('/', '\\') + (if ('\\' in base) "\\" else "/") + name
}

data class HostFolder(val name: String, val path: String)
data class FolderListing(val path: String, val folders: List<HostFolder>)

sealed interface AddProject {
  data class Folder(val path: String) : AddProject
  data class New(val name: String) : AddProject
  data class Clone(val url: String, val destination: String) : AddProject

  fun problem(machine: AdminMachine): String? = when {
    !machine.online -> "Computer offline"
    this is Clone && !machine.sourceWrite -> "Source control write permission required"
    this !is Clone && !machine.operate -> "Project management permission required"
    this is New && (name.trim().length !in 1..200 || name.trim() in dotNames ||
      name.any { it.isISOControl() || it in "/\\" }) -> "Enter a project name"
    this is Clone && normalizeCloneUrl(url) == null -> "Enter a valid Git repository URL"
    this is Clone && !validHostPath(destination, machine) || this is Folder && !validHostPath(path, machine) -> "Enter an absolute folder path"
    else -> null
  }
}

internal fun projectId() = ProjectId(Random.nextBytes(16).toHexString())

@OptIn(ExperimentalTime::class)
internal fun AddProject.request(id: ProjectId): Pair<String, String> = when (this) {
  is AddProject.New -> "projects.createNew" to mapOf("name" to quote(name.trim())).json()
  is AddProject.Folder -> "projects.mutate" to mapOf(
    "type" to quote("project.create"), "commandId" to quote(projectId().value), "projectId" to quote(id.value),
    "title" to quote(folderName(path).ifBlank { path.trim() }), "workspaceRoot" to quote(path.trim()),
    "createWorkspaceRootIfMissing" to "true", "defaultModelSelection" to "null",
  ).json()
  is AddProject.Clone -> "projectClone.start" to mapOf(
    "projectId" to quote(id.value), "createdAt" to quote(Clock.System.now().toString()),
    "title" to quote(folderName(destination).ifBlank { destination.trim() }),
    "remoteUrl" to quote(requireNotNull(normalizeCloneUrl(url))), "destinationPath" to quote(destination.trim()),
  ).json()
}
