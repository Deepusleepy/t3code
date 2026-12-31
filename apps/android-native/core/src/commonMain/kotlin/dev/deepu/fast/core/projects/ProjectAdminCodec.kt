package dev.deepu.fast.core.projects

import dev.deepu.fast.core.EnvironmentId
import dev.deepu.fast.core.ProjectId
import dev.deepu.fast.core.domain.*
import dev.deepu.fast.core.newthread.checkout
import dev.deepu.fast.core.present.ProjectCheckout
import dev.deepu.fast.core.pulls.MAX_REPLY
import dev.deepu.fast.core.wire.*
import dev.deepu.fast.core.wire.JsonWriter.quote

internal typealias Fields = Map<String, String>

internal fun String.fields(): Fields {
  val reader = JsonReader(this)
  reader.beginObject()
  return buildMap {
    while (true) {
      val key = reader.nextKeyString() ?: break
      put(key, reader.readRaw())
    }
    reader.expectEnd()
  }
}

internal fun Fields.json() = entries.joinToString(",", "{", "}") { (k, v) -> quote(k) + ":" + v }
internal fun Fields.child(key: String) = get(key)?.takeUnless { it == "null" }?.fields().orEmpty()
internal fun Fields.text(key: String) = get(key)?.let { JsonReader(it).readStringOrNull() }
internal fun Fields.required(key: String) = text(key)?.takeIf { it.isNotBlank() } ?: throw WireFault("Missing $key")
internal fun Fields.rows(key: String, limit: Int = Int.MAX_VALUE): List<Fields> = buildList {
  val reader = JsonReader(getValue(key))
  reader.beginArray()
  while (reader.nextElement()) {
    if (size == limit) reader.fail("too many entries")
    add(reader.readRaw().fields())
  }
}

internal fun JsonReader.checkBrowseSize() {
  val length = limit - pos
  if (length <= MAX_REPLY / 3) return
  if (length > MAX_REPLY) fail("folder listing too large")
  var bytes = length
  for (index in pos until limit) {
    val char = text[index]
    if (char < '\u0080') continue
    bytes += if (char < '\u0800' || char.isSurrogate()) 1 else 2
    if (bytes > MAX_REPLY) fail("folder listing too large")
  }
}

internal fun readFolders(json: String): FolderListing {
  JsonReader(json).checkBrowseSize()
  val fields = json.fields()
  return FolderListing(fields.required("parentPath"), fields.rows("entries", 1000).map {
    HostFolder(it.required("name"), it.required("fullPath"))
  })
}

internal data class ProjectSnapshot(val sequence: Long, val projects: List<ProjectCheckout>)

internal fun readProjects(json: String, environment: EnvironmentId, scratch: String?): ProjectSnapshot {
  val reader = JsonReader(json)
  var projects: List<ProjectCheckout>? = null
  var sequence: Long? = null
  reader.beginObject()
  while (true) {
    when (reader.nextKeyString() ?: break) {
      "snapshotSequence" -> sequence = reader.readCount()
      "projects" -> projects = buildList {
        reader.beginArray()
        while (reader.nextElement()) {
          val project = readCheckout(reader.readRaw(), environment, scratch)
          if (!project.isScratch) add(project)
        }
      }
      else -> reader.skipValue()
    }
  }
  reader.expectEnd()
  return ProjectSnapshot(requireNotNull(sequence), requireNotNull(projects))
}

internal fun readCheckout(json: String, environment: EnvironmentId, scratch: String?): ProjectCheckout {
  val row = json.fields()
  fun time(key: String) = row[key]?.let { JsonReader(it).readTimestamp() } ?: Timestamp.None
  return Project(
    ProjectId(row.required("id")), row.required("title"), row.required("workspaceRoot"),
    row["repositoryIdentity"]?.takeUnless { it == "null" }?.let(::RawJson),
    time("createdAt"), time("updatedAt"), time("archivedAt"),
  ).checkout(environment, scratch, time("pinnedAt").isPresent)
}

sealed interface ProjectChange {
  data class Rename(val title: String) : ProjectChange
  data class Pin(val pinned: Boolean) : ProjectChange
  data class Archive(val archived: Boolean) : ProjectChange
  data object Remove : ProjectChange
}

internal fun ProjectChange.payload(id: ProjectId, command: String): String = buildMap {
  put("commandId", quote(command))
  put("projectId", quote(id.value))
  put("type", quote(if (this@payload == ProjectChange.Remove) "project.delete" else "project.update"))
  when (val change = this@payload) {
    is ProjectChange.Rename -> put("title", quote(change.title.trim().also { require(it.isNotEmpty()) }))
    is ProjectChange.Pin -> put("pinned", change.pinned.toString())
    is ProjectChange.Archive -> put("archived", change.archived.toString())
    ProjectChange.Remove -> put("force", "true")
  }
}.json()

enum class WorkspaceMode(val wire: String) { Local("local"), Worktree("worktree") }
enum class PermissionMode(val wire: String) {
  Ask("approval-required"), Edits("auto-accept-edits"), Auto("auto"), Full("full-access")
}

data class WorkspaceDefaults(
  val model: ModelSelection? = null,
  val fallback: ModelSelection? = null,
  val workspace: WorkspaceMode? = null,
  val permission: PermissionMode = PermissionMode.Full,
  val settleMerged: Boolean = true,
  val inactiveDays: Int? = 7,
  val keepPullRequests: Boolean = false,
) {
  init { require(inactiveDays == null || inactiveDays in 1..90) }
}

private val instancePattern = Regex("[A-Za-z][A-Za-z0-9_-]{0,63}")

fun validModel(instance: String, model: String) = instance.matches(instancePattern) && model.isNotBlank()

private fun ModelSelection?.encoded(): String {
  if (this == null) return "null"
  val instance = requireNotNull(instanceId)
  require(validModel(instance, model))
  return buildMap {
    put("instanceId", quote(instance))
    put("model", quote(model.trim()))
    options?.let { put("options", it.encodeOptions()) }
  }.json()
}

private fun WorkspaceDefaults.encoded(): Fields = mapOf(
  "defaultModelSelection" to model.encoded(),
  "fallbackModelSelection" to fallback.encoded(),
  "defaultThreadEnvMode" to (workspace?.wire?.let(::quote) ?: "null"),
  "defaultRuntimeMode" to quote(permission.wire),
  "sidebarAutoSettleOnMerge" to settleMerged.toString(),
  "sidebarAutoSettleAfterDays" to inactiveDays.toString(),
  "sidebarAutoSettleKeepPullRequests" to keepPullRequests.toString(),
)

internal fun Fields.defaults(overrides: Fields = emptyMap()): WorkspaceDefaults {
  val fields = this + overrides
  fun model(key: String) = fields[key]?.takeUnless { it == "null" }?.let {
    RecordReader(JsonReader(it), StringPool(), null).selection()
  }
  val mode = fields.text("defaultRuntimeMode") ?: "full-access"
  return WorkspaceDefaults(
    model("defaultModelSelection"), model("fallbackModelSelection"),
    fields.text("defaultThreadEnvMode")?.let { value -> WorkspaceMode.entries.first { it.wire == value } },
    PermissionMode.entries.first { it.wire == mode },
    fields["sidebarAutoSettleOnMerge"]?.toBooleanStrict() ?: true,
    when (val days = fields["sidebarAutoSettleAfterDays"]) {
      null -> 7
      "null" -> null
      else -> days.toInt()
    },
    fields["sidebarAutoSettleKeepPullRequests"]?.toBooleanStrict() ?: false,
  )
}

internal fun settingsPatch(fields: Fields) = mapOf("patch" to fields.json()).json()

internal fun Fields.defaultsPatch(project: ProjectId?, before: WorkspaceDefaults, after: WorkspaceDefaults?): String {
  val previous = before.encoded()
  val changed = after?.encoded()?.filter { (name, value) -> previous[name] != value }
  if (project == null) return settingsPatch(requireNotNull(changed))
  val overrides = child("projectSettingsOverrides").child(project.value).toMutableMap()
  if (changed == null) {
    overrides.keys.removeAll(previous.keys - "fallbackModelSelection")
  } else {
    require("fallbackModelSelection" !in changed)
    overrides.putAll(changed)
    if (overrides["defaultThreadEnvMode"] == "null") overrides.remove("defaultThreadEnvMode")
  }
  val entry = if (overrides.isEmpty()) "null" else overrides.json()
  return settingsPatch(mapOf("projectSettingsOverrides" to mapOf(project.value to entry).json()))
}
