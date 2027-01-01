package dev.deepu.fast.core.views

import dev.deepu.fast.core.issues.IssueFilter
import dev.deepu.fast.core.pulls.PullSearch
import kotlin.reflect.KClass

sealed interface ViewScope {
  data class Issue(val filter: IssueFilter) : ViewScope
  data class PullRequest(val filter: PullSearch) : ViewScope

  fun normalized(): ViewScope = when (this) {
    is Issue -> Issue(filter.copy(
      search = filter.search.trim(),
      project = filter.project?.canonical,
      labels = buildSet { filter.labels.mapTo(this) { it.trim() } },
      assignee = filter.assignee?.trim(),
    ))
    is PullRequest -> PullRequest(filter.copy(
      text = filter.text.trim(),
      filters = filter.filters.copy(label = filter.filters.label.trim()),
    ))
  }
}

data class SavedView(val id: String, val name: String, val scope: ViewScope) {
  fun matches(currentScope: ViewScope) = scope.normalized() == currentScope.normalized()
}

class SavedViewsStore private constructor(val views: List<SavedView>) {
  constructor() : this(emptyList())

  companion object {
    const val MAX_VIEWS = 64

    fun restore(entries: Sequence<SavedView>): SavedViewsStore {
      val ids = mutableSetOf<String>()
      val names = mutableSetOf<Pair<KClass<out ViewScope>, String>>()
      return SavedViewsStore(buildList {
        for (entry in entries.take(MAX_VIEWS)) {
          val name = entry.name.trim()
          if (entry.id.isBlank() || entry.id in ids || name.length !in 1..80) continue
          if (!names.add(entry.scope::class to name.lowercase())) continue
          ids.add(entry.id)
          add(SavedView(entry.id, name, entry.scope.normalized()))
        }
      })
    }
  }

  fun forScope(scope: ViewScope) = views.filter { it.scope::class == scope::class }

  fun nameError(name: String, scope: ViewScope, editing: String? = null): String? {
    val trimmed = name.trim()
    return when {
      editing == null && views.size >= MAX_VIEWS -> "Delete a saved view before adding another."
      trimmed.isEmpty() -> "Enter a name for this view."
      trimmed.length > 80 -> "Use 80 characters or fewer."
      views.any { it.scope::class == scope::class && it.id != editing && it.name.equals(trimmed, true) } ->
        "A view with this name already exists."
      else -> null
    }
  }

  fun save(id: String, name: String, scope: ViewScope): SavedViewsStore {
    require(id.isNotBlank() && views.none { it.id == id })
    require(nameError(name, scope) == null)
    return SavedViewsStore(buildList {
      addAll(views)
      add(SavedView(id, name.trim(), scope.normalized()))
    })
  }

  fun update(id: String, scope: ViewScope) = replace(id) {
    require(it.scope::class == scope::class)
    it.copy(scope = scope.normalized())
  }

  fun rename(id: String, name: String) = replace(id) {
    require(nameError(name, it.scope, id) == null)
    it.copy(name = name.trim())
  }

  fun delete(id: String) = SavedViewsStore(buildList { views.filterTo(this) { it.id != id } })

  private fun replace(id: String, change: (SavedView) -> SavedView) = SavedViewsStore(buildList {
    views.mapTo(this) { if (it.id == id) change(it) else it }
  })
}
