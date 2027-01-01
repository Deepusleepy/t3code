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
  write = { store -> putString("views", JSONArray(store.views.map { it.encode() }).toString()) },
) {
  fun save(id: String, name: String, scope: ViewScope) = update { store ->
    store.save(id, store.availableName(name, scope), scope)
  }

  fun rename(view: SavedView, name: String) = update { store ->
    store.rename(view.id, store.availableName(name, view.scope, view.id))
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

private fun JSONObject.string(key: String) = opt(key) as? String

private fun JSONObject.scope(): ViewScope {
  val computer = string("computer")?.let(::EnvironmentId)
  val query = getString("query")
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
            val label = labels.getString(index)
            require(label.isNotBlank() && label.length <= 200)
            add(label)
          }
        },
        assignee = string("assignee"),
        involvement = Involvement.valueOf(getString("involvement")),
        sort = IssueSort.valueOf(getString("sort")),
      ))
    }
    "pullRequest" -> ViewScope.PullRequest(PullSearch(
      text = query,
      status = PullStatus.valueOf(getString("status")),
      computer = computer,
      repository = string("repository"),
      filters = PullFilters(
        involvement = PullInvolvement.valueOf(getString("involvement")),
        drafts = getBoolean("drafts"),
        checks = string("checks")?.let(ChecksState::valueOf),
        label = getString("label"),
      ),
    ))
    else -> error("Unknown saved view")
  }
}

private fun decode(text: String?): SavedViewsStore {
  var store = SavedViewsStore()
  val entries = runCatching { JSONArray(text ?: "[]") }.getOrNull() ?: return store
  for (index in 0 until entries.length()) {
    val entry = entries.optJSONObject(index) ?: continue
    store = runCatching { store.save(entry.getString("id"), entry.getString("name"), entry.scope()) }.getOrDefault(store)
  }
  return store
}
