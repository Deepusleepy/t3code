package dev.deepu.fast.app.views

import android.content.Context
import dev.deepu.fast.app.FastApp
import dev.deepu.fast.app.theme.DevicePrefs
import dev.deepu.fast.core.EnvironmentId
import dev.deepu.fast.core.ProjectId
import dev.deepu.fast.core.issues.*
import dev.deepu.fast.core.pulls.*
import dev.deepu.fast.core.views.*
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import org.json.JSONArray
import org.json.JSONObject

internal class SavedViewsPrefs(
  private val app: Context,
  scope: CoroutineScope,
  firstFrame: Deferred<Unit>? = (app.applicationContext as? FastApp)?.firstFrame,
) : DevicePrefs<SavedViewsStore>(
  app, "saved-views", SavedViewsStore(), scope, firstFrame,
  read = { decode(it["views"] as? String) },
  write = { store -> store.encoded()?.let { putString("views", it) } },
) {
  fun save(id: String, name: String, scope: ViewScope) = edit { store ->
    if (store.views.size >= SavedViewsStore.MAX_VIEWS || store.views.any { it.id == id }) store
    else store.save(id, store.availableName(name, scope), scope)
  }

  fun rename(view: SavedView, name: String) = edit { store ->
    store.rename(view.id, store.availableName(name, view.scope, view.id))
  }

  fun replace(view: SavedView, scope: ViewScope) = edit { it.update(view.id, scope) }

  @Synchronized
  private fun edit(change: (SavedViewsStore) -> SavedViewsStore): Boolean {
    val previous = state.value
    update { store -> change(store).takeIf { it.encoded() != null } ?: store }
    return previous !== state.value
  }

  companion object {
    private var instance: SavedViewsPrefs? = null

    @Synchronized
    fun get(context: Context): SavedViewsPrefs {
      val app = context.applicationContext
      return instance?.takeIf { it.app === app }
        ?: SavedViewsPrefs(app, CoroutineScope(SupervisorJob() + Dispatchers.IO)).also { instance = it }
    }
  }
}

private fun SavedViewsStore.availableName(name: String, scope: ViewScope, editing: String? = null): String {
  val base = name.trim().take(80)
  require(base.isNotEmpty())
  var candidate = base
  var next = 2
  while (nameError(candidate, scope, editing) != null) {
    val suffix = " (${next++})"
    candidate = base.take(80 - suffix.length) + suffix
  }
  return candidate
}

private const val MAX_BYTES = 64 * 1024

private fun String.fits() = length <= MAX_BYTES && toByteArray().size <= MAX_BYTES

private fun SavedViewsStore.encoded(): String? {
  if (views.size > SavedViewsStore.MAX_VIEWS) return null
  val entries = JSONArray()
  for (view in views) {
    val valid = when (val scope = view.scope) {
      is ViewScope.Issue -> with(scope.filter) {
        search.length <= 200 && (assignee == null || assignee.orEmpty().length in 1..200) &&
          labels.size <= 20 && labels.all { it.length in 1..200 }
      }
      is ViewScope.PullRequest -> scope.filter.text.length <= 200 && scope.filter.filters.label.length <= 200
    }
    if (!valid) return null
    entries.put(view.encode())
  }
  return entries.toString().takeIf { it.fits() }
}

private fun SavedView.encode() = JSONObject().apply {
  put("id", id)
  put("name", name)
  when (val value = scope) {
    is ViewScope.Issue -> with(value.filter) {
      put("list", "issue")
      put("query", search)
      put("computer", computer?.value)
      put("category", category?.name)
      put("projectId", projectId?.value)
      put("tracker", project?.tracker)
      put("host", project?.host)
      put("scope", project?.scope)
      put("labels", JSONArray(labels))
      put("assignee", assignee)
      put("involvement", involvement.name)
      put("sort", sort.name)
    }
    is ViewScope.PullRequest -> with(value.filter) {
      put("list", "pullRequest")
      put("sort", sort.name)
      put("query", text)
      put("computer", computer?.value)
      put("repository", repository)
      put("status", status.name)
      put("involvement", filters.involvement.name)
      put("drafts", filters.drafts)
      put("checks", filters.checks?.name)
      put("label", filters.label)
    }
  }
}

private fun JSONObject.string(key: String) = if (isNull(key)) null else get(key) as String

private fun String.field(allowEmpty: Boolean = false): String {
  if (allowEmpty && isEmpty()) return ""
  return trim().also { require(it.length in 1..200) }
}

private fun JSONObject.scope(): ViewScope {
  val computer = string("computer")?.let(::EnvironmentId)
  val query = (get("query") as String).field(allowEmpty = true)
  return when (getString("list")) {
    "issue" -> {
      val labels = getJSONArray("labels")
      require(labels.length() <= 20)
      ViewScope.Issue(IssueFilter(
        category = string("category")?.let(IssueCategory::valueOf),
        project = string("tracker")?.let { IssueScope(it, getString("host"), getString("scope")) },
        search = query,
        computer = computer,
        projectId = string("projectId")?.let(::ProjectId),
        labels = buildSet {
          for (index in 0 until labels.length()) {
            add((labels.get(index) as String).field())
          }
        },
        assignee = string("assignee")?.field(),
        involvement = Involvement.valueOf(getString("involvement")),
        sort = IssueSort.valueOf(getString("sort")),
      ))
    }
    "pullRequest" -> ViewScope.PullRequest(PullSearch(
      text = query,
      status = PullStatus.valueOf(getString("status")),
      sort = string("sort")?.let(PullsSort::valueOf) ?: PullsSort.Updated,
      computer = computer,
      repository = string("repository"),
      filters = PullFilters(
        involvement = PullInvolvement.valueOf(getString("involvement")),
        drafts = getBoolean("drafts"),
        checks = string("checks")?.let(ChecksState::valueOf),
        label = (get("label") as String).field(allowEmpty = true),
      ),
    ))
    else -> error("Unknown saved view")
  }
}

internal fun decode(text: String?): SavedViewsStore {
  if (text == null || !text.fits()) return SavedViewsStore()
  val entries = runCatching { JSONArray(text) }.getOrNull() ?: return SavedViewsStore()
  return SavedViewsStore.restore((0 until minOf(entries.length(), SavedViewsStore.MAX_VIEWS)).asSequence().mapNotNull { index ->
    val entry = entries.optJSONObject(index) ?: return@mapNotNull null
    runCatching { SavedView(entry.get("id") as String, entry.get("name") as String, entry.scope()) }.getOrNull()
  })
}
