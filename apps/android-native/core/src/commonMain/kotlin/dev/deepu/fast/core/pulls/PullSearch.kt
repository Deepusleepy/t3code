package dev.deepu.fast.core.pulls

import dev.deepu.fast.core.EnvironmentId
import dev.deepu.fast.core.wire.JsonWriter.quote

enum class PullStatus(internal val wire: String, val state: PullsFilter, val exact: PullRequestState? = null) {
  All("all", PullsFilter.All), Open("open", PullsFilter.Open), NeedsReview("open", PullsFilter.NeedsReview),
  Merged("merged", PullsFilter.MergedOrClosed, PullRequestState.Merged), Closed("closed", PullsFilter.MergedOrClosed, PullRequestState.Closed),
}

enum class PullInvolvement(val wire: String) { All("all"), Author("authored"), Reviewer("reviewing") }

data class PullFilters(
  val involvement: PullInvolvement = PullInvolvement.All,
  val drafts: Boolean = false,
  val checks: ChecksState? = null,
  val label: String = "",
) {
  internal fun parameters() = buildString {
    if (involvement != PullInvolvement.All) append(",\"involvement\":").append(quote(involvement.wire))
    val filters = buildList {
      if (drafts) add("\"draft\":\"only\"")
      if (checks != null && checks != ChecksState.Pending) add("\"checks\":" + quote(checks.name.lowercase()))
      if (label.isNotBlank()) add("\"labels\":[[" + quote(label.trim()) + "]]")
    }
    if (filters.isNotEmpty()) append(filters.joinToString(",", ",\"filters\":{", "}"))
  }

  fun matches(entry: PullRequestEntry) = when (involvement) {
    PullInvolvement.All -> true
    PullInvolvement.Author -> !entry.viewer.isNullOrBlank() && entry.viewer.equals(entry.author?.login, true)
    PullInvolvement.Reviewer -> entry.viewerReviewRequested
  } && (!drafts || entry.state == PullRequestState.Draft) &&
    (checks == null || checks == entry.checksState) &&
    (label.isBlank() || entry.labels.any { it.name.equals(label.trim(), true) })
}

data class PullSearch(
  val text: String = "",
  val status: PullStatus = PullStatus.Open,
  val computer: EnvironmentId? = null,
  val repository: String? = null,
  val filters: PullFilters = PullFilters(),
  val sort: PullsSort = PullsSort.Updated,
)

private val pullUrl = Regex("""https?://([^/\s]+)/([^?#\s]+?)/(?:pulls?|-/merge_requests|merge_requests|pull-requests)/(\d+)(?:[/?#].*)?""", RegexOption.IGNORE_CASE)

data class PullLookup(val number: Int, val repository: String?) {
  fun matches(entry: PullRequestEntry) = entry.key.number == number &&
    (repository == null || repository.equals(entry.key.repositoryKey, true) ||
      pullUrl.matchEntire(entry.url)?.let { it.groupValues[1] + "/" + it.groupValues[2] }.equals(repository, true))
}

fun pullLookup(input: String): PullLookup? {
  val query = input.trim()
  val match = pullUrl.matchEntire(query)
  val number = (match?.groupValues?.get(3) ?: query.removePrefix("#")).toIntOrNull() ?: return null
  if (number <= 0) return null
  return PullLookup(number, match?.let { it.groupValues[1] + "/" + it.groupValues[2] })
}

fun PullRequestSource.lookups(lookup: PullLookup, repository: String?): List<PullRequestRef> {
  if (!online) return emptyList()
  val denied = page.errors.filterNot { it.mayRetain }.map { it.projectId }
  val candidates = buildList {
    page.entries.forEach { entry ->
      if (lookup.repository == null || lookup.matches(entry) || lookup.repository.equals(entry.key.repositoryKey, true)) {
        add(entry.ref.copy(key = entry.ref.key.copy(number = lookup.number)))
      }
    }
    projects.forEach { (id, canonical) ->
      if (canonical.count { it == '/' } < 2 || lookup.repository != null && !lookup.repository.equals(canonical, true)) return@forEach
      add(PullRequestRef(environment, id, PullRequestKey(canonical.substringBefore('/'), canonical.substringAfter('/'), lookup.number)))
    }
  }
  return candidates.filter { it.projectId !in denied && (repository == null || it.key.repositoryKey.equals(repository, true)) }
    .distinctBy { it.key.repositoryKey }
}
