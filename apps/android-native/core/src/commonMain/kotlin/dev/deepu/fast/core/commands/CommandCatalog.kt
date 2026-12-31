package dev.deepu.fast.core.commands

enum class Kind { Command, Skill, File, Folder }

enum class BuiltIn(val command: String) {
  Model("model"), Side("side"), Btw("btw"), Clear("clear"), Usage("usage"),
}

data class Suggestion(
  val kind: Kind,
  val name: String,
  val description: String = "",
  val displayName: String = "",
  val action: BuiltIn? = null,
) {
  val key = "$kind:$name"
  val title = when (kind) {
    Kind.Command -> "/$name"
    Kind.Skill -> displayName.ifEmpty { name }
    Kind.File, Kind.Folder -> name.substringAfterLast('/')
  }
}

class CommandCatalog internal constructor(
  commands: List<Suggestion> = emptyList(),
  skills: List<Suggestion> = emptyList(),
  private val nativeFirst: Boolean = false,
) {
  private val commands = commands.associateBy { it.name.lowercase() }
  private val skills = skills.distinctBy { it.name.lowercase() }
  private val skillNames = this.skills.mapTo(HashSet()) { it.name.lowercase() }

  fun match(trigger: Trigger, actions: Set<BuiltIn>): List<Suggestion> {
    val query = trigger.query
    val ranked = Matches()
    val slash = trigger.marker == '/'
    val offerCommands = slash && trigger.promptStart
    if (slash) {
      for (item in builtIns) {
        if (item.action !in actions || (!offerCommands && item.action != BuiltIn.Model)) continue
        ranked.add(item, score(item.name, query))
      }
    }
    if (offerCommands) {
      for ((name, command) in commands) {
        if (name == "usage-limits" || actions.any { it.command == name }) continue
        if (nativeFirst || name !in skillNames) ranked.add(command, score(command.name, query))
      }
    }
    val skillQuery = when {
      query.equals("skill", true) -> ""
      query.startsWith("skill:", true) -> query.substring(6)
      else -> query
    }
    for (skill in skills) {
      if (offerCommands && nativeFirst && skill.name.lowercase() in commands) continue
      var value = score(skill.name, skillQuery)
      if (value > 0 && skill.displayName.isNotEmpty()) value = minOf(value, score(skill.displayName, skillQuery))
      if (value == NO_MATCH && skill.description.contains(skillQuery, true)) value = 5
      ranked.add(skill, value)
    }
    return ranked.items
  }

  companion object {
    val Empty = CommandCatalog()
    private val builtIns = BuiltIn.entries.map { Suggestion(Kind.Command, it.command, action = it) }
  }
}

internal const val LIMIT = 20
private const val NO_MATCH = 6

private fun score(value: String, query: String): Int {
  if (query.isEmpty() || value.equals(query, true)) return 0
  if (value.startsWith(query, true)) return 1
  val index = value.indexOf(query, ignoreCase = true)
  if (index > 0) return if (value[index - 1] in "-_/ ") 2 else 3
  var matched = 0
  for (ch in value) {
    if (ch.equals(query[matched], true) && ++matched == query.length) return 4
  }
  return NO_MATCH
}

internal class Matches {
  private val scores = IntArray(LIMIT)
  val items = ArrayList<Suggestion>(LIMIT)

  fun addPath(item: Suggestion, query: String) {
    if (items.none { it.name == item.name }) add(item, minOf(score(item.title, query), score(item.name, query)))
  }

  fun add(item: Suggestion, score: Int) {
    if (score == NO_MATCH) return
    var index = items.size
    while (index > 0 && scores[index - 1] > score) index--
    if (index == LIMIT) return
    if (items.size == LIMIT) items.removeAt(LIMIT - 1)
    scores.copyInto(scores, index + 1, index, items.size)
    scores[index] = score
    items.add(index, item)
  }
}
