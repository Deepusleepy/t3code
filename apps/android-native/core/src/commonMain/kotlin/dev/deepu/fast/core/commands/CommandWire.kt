package dev.deepu.fast.core.commands

import dev.deepu.fast.core.lane.Rpc
import dev.deepu.fast.core.lane.wire.PlainRpcs
import dev.deepu.fast.core.lane.wire.ProjectEntry
import dev.deepu.fast.core.lane.wire.SearchEntriesQuery
import dev.deepu.fast.core.wire.JsonReader
import dev.deepu.fast.core.wire.JsonWriter
import dev.deepu.fast.core.wire.KeyTable
import dev.deepu.fast.core.wire.readMembers

private object Fields : KeyTable() {
  val providers = key("providers")
  val instance = key("instanceId")
  val driver = key("driver")
  val snapshots = key("workspaceSnapshots")
  val cwd = key("cwd")
  val commands = key("slashCommands")
  val skills = key("skills")
  val name = key("name")
  val display = key("displayName")
  val description = key("description")
  val short = key("shortDescription")
  val enabled = key("enabled")
  val invocable = key("userInvocable")
  val entries = key("entries")
}

internal fun entriesRpc(query: String) = searchRpc(query.replace('\\', '/').removePrefix("./"))

private fun searchRpc(query: String) = Rpc<String, List<Suggestion>>(PlainRpcs.searchEntries.tag, { root, out ->
  SearchEntriesQuery(root, query, LIMIT.toLong()).write(out)
}) { reader ->
  val ranked = Matches()
  reader.readMembers(Fields) { key ->
    if (key != Fields.entries) reader.skipValue()
    else {
      reader.beginArray()
      while (reader.nextElement()) {
        val entry = ProjectEntry.read(reader)
        val kind = when (entry.kind) {
          "file" -> Kind.File
          "directory" -> Kind.Folder
          else -> continue
        }
        if (entry.path.isEmpty() || entry.path.any { it < ' ' }) continue
        ranked.addPath(Suggestion(kind, entry.path, entry.path.substringBeforeLast('/', "")), query)
      }
    }
  }
  ranked.items
}

internal fun catalogRpc(instance: String, root: String) = Rpc<Unit, CommandCatalog>("server.refreshProviders", { _, out ->
  out.append("{\"instanceId\":")
  JsonWriter.quote(out, instance)
  out.append(",\"cwd\":")
  JsonWriter.quote(out, root)
  out.append('}')
}) { reader ->
  var catalog = CommandCatalog.Empty
  reader.readMembers(Fields) { key ->
    if (key == Fields.providers) reader.selected(Fields.instance, instance) { catalog = reader.catalog(root) }
    else reader.skipValue()
  }
  catalog
}

private inline fun JsonReader.selected(field: Int, value: String, read: () -> Unit) {
  beginArray()
  while (nextElement()) {
    var matches = false
    prescan(Fields) { key ->
      if (key == field) matches = readString() == value
      key == field
    }
    if (matches) read() else skipValue()
  }
}

private fun JsonReader.catalog(root: String): CommandCatalog {
  var nativeFirst = false
  var commands = emptyList<Suggestion>()
  var skills = emptyList<Suggestion>()
  var localCommands: List<Suggestion>? = null
  var localSkills: List<Suggestion>? = null
  readMembers(Fields) { key ->
    when (key) {
      Fields.driver -> nativeFirst = readString() == "antigravity"
      Fields.commands -> if (localCommands == null) commands = suggestions(Kind.Command) else skipValue()
      Fields.skills -> if (localSkills == null) skills = suggestions(Kind.Skill) else skipValue()
      Fields.snapshots -> selected(Fields.cwd, root) {
        readMembers(Fields) { member ->
          when (member) {
            Fields.commands -> localCommands = suggestions(Kind.Command)
            Fields.skills -> localSkills = suggestions(Kind.Skill)
            else -> skipValue()
          }
        }
      }
      else -> skipValue()
    }
  }
  return CommandCatalog(localCommands ?: commands, localSkills ?: skills, nativeFirst)
}

private fun JsonReader.suggestions(kind: Kind) = buildList {
  beginArray()
  while (nextElement()) {
    var name = ""
    var display = ""
    var description = ""
    var short = ""
    var enabled = kind == Kind.Command
    var invocable = true
    readMembers(Fields) { key ->
      when (key) {
        Fields.name -> name = readString().trim()
        Fields.display -> display = readString()
        Fields.description -> description = readString()
        Fields.short -> short = readString()
        Fields.enabled -> enabled = readBoolean()
        Fields.invocable -> invocable = readBoolean()
        else -> skipValue()
      }
    }
    if (enabled && invocable && name.isNotEmpty() && name.none { it.isWhitespace() }) {
      add(Suggestion(kind, name, short.ifEmpty { description }, display))
    }
  }
}
