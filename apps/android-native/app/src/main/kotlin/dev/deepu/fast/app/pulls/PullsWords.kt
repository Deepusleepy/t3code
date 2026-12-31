package dev.deepu.fast.app.pulls

import dev.deepu.fast.core.pulls.*

internal enum class Filter(val label: String, val state: PullsFilter, val exact: PullRequestState? = null) {
  All("All", PullsFilter.All),
  Open("Open", PullsFilter.Open),
  NeedsReview("Needs review", PullsFilter.NeedsReview),
  Merged("Merged", PullsFilter.MergedOrClosed, PullRequestState.Merged),
  Closed("Closed", PullsFilter.MergedOrClosed, PullRequestState.Closed),
}

internal fun PullRequestEntry.matches(query: String): Boolean =
  query.isEmpty() || title.contains(query, true) || key.repositoryKey.contains(query, true) ||
    "#${key.number}".contains(query) || author?.login?.contains(query.removePrefix("@"), true) == true ||
    headBranch.contains(query, true)

internal fun PullRequestProblem.words() = when (this) {
  PullRequestProblem.Offline -> "Computer offline"
  PullRequestProblem.Denied -> "Access denied"
  PullRequestProblem.Unsupported -> "Unavailable on this computer"
  PullRequestProblem.Malformed -> "Couldn’t read the response"
  PullRequestProblem.Failed -> "Couldn’t load data"
}

internal fun ReviewDecision.words() = when (this) {
  ReviewDecision.Approved -> "Approved"
  ReviewDecision.ChangesRequested -> "Changes requested"
  ReviewDecision.ReviewRequired -> "Review required"
}

internal fun PullRequestCheck.words() = when {
  placeholder -> "Incomplete"
  unreported -> "Not reported"
  status == CheckStatus.ActionRequired -> "Action required"
  else -> status.name
}

internal fun PullRequestReviewThread.heading() = buildList {
  add((path ?: "Overview") + (line?.let { ":$it" } ?: ""))
  add(if (isResolved) "Resolved" else "Unresolved")
  if (isOutdated) add("Outdated")
}.joinToString(" · ")
