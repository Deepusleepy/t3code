package dev.deepu.fast.core.search

import dev.deepu.fast.core.EnvironmentId
import dev.deepu.fast.core.MessageId
import dev.deepu.fast.core.ThreadRef
import dev.deepu.fast.core.domain.ShellState
import dev.deepu.fast.core.present.ThreadListPresenter
import dev.deepu.fast.core.present.ThreadListRow
import java.text.Normalizer
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

data class SearchHit(
  val ref: ThreadRef,
  val title: String,
  val project: String,
  val computer: String,
  val snippet: String? = null,
  val message: MessageId? = null,
  internal val rank: Int = 0,
  internal val quality: Double = 0.0,
  internal val hits: Long = 0,
  internal val updated: Long = 0,
)

private val ranked = compareByDescending<SearchHit> { it.rank }.thenByDescending { it.quality }.thenByDescending { it.hits }
  .thenByDescending { it.updated }.thenBy { it.ref.environmentId.value }.thenBy { it.ref.threadId.value }

class SearchTerms(query: String) {
  private val phrase = fold(query.trim())
  private val words = phrase.split(Regex("\\s+")).filter(String::isNotBlank).distinct()

  private fun fold(text: String): String {
    val lower = text.lowercase()
    if (lower.all { it.code < 128 }) return lower
    return Normalizer.normalize(lower, Normalizer.Form.NFD).filterNot { it.category == CharCategory.NON_SPACING_MARK }
  }

  fun highlights(text: String): List<IntRange> {
    val offsets = ArrayList<Int>()
    val folded = buildString {
      for ((index, char) in text.withIndex()) {
        val part = fold(char.toString())
        repeat(part.length) { offsets.add(index) }
        append(part)
      }
    }
    offsets.add(text.length)
    return buildList {
      for (word in words) {
        var at = folded.indexOf(word)
        while (at >= 0) {
          add(offsets[at] until offsets[at + word.length])
          at = folded.indexOf(word, at + word.length)
        }
      }
    }
  }

  suspend fun matches(
    scope: SearchScope,
    rows: List<ThreadListRow>,
    labels: Map<EnvironmentId, String>,
    pages: List<SearchPage>,
    shell: (EnvironmentId) -> ShellState?,
  ): List<SearchHit> {
    if (words.isEmpty()) return emptyList()
    val context = currentCoroutineContext()
    val found = HashMap<ThreadRef, SearchHit>()
    val remote = pages.flatMap { page -> page.result?.matches.orEmpty().map { ThreadRef(page.host.id, it.threadId) } }.toHashSet()
    val candidates = ArrayList<ThreadListRow>()
    for ((host, result) in pages) {
      if (result == null || !scope.includes(host.id)) continue
      val live = shell(host.id) ?: continue
      val presenter = ThreadListPresenter(host.id, host.label)
      for (summary in result.threads) {
        if (summary.id.value in live.threads || !ThreadListPresenter.isListed(summary)) continue
        val title = live.projects[summary.projectId.value]?.title.orEmpty()
        candidates.add(presenter.rowOf(summary, title, System.currentTimeMillis()))
      }
    }
    val known = HashMap<ThreadRef, ThreadListRow>()
    for ((index, row) in (rows.asSequence() + candidates.asSequence()).withIndex()) {
      if (index % 128 == 0) context.ensureActive()
      val name = row.title ?: continue
      if (!scope.includes(row)) continue
      if (row.ref in remote) known[row.ref] = row
      val host = labels[row.ref.environmentId] ?: row.environmentLabel.orEmpty()
      val title = fold(name)
      val rank = when {
        title == phrase -> 5
        title.startsWith(phrase) -> 4
        words.all { it in title } -> 3
        else -> {
          val metadata = fold(row.projectTitle + " " + host)
          if (words.any { it !in title && it !in metadata }) continue
          1
        }
      }
      found[row.ref] = SearchHit(row.ref, name, row.projectTitle, host, rank = rank, updated = row.updatedAtEpochMs)
    }
    for ((host, result) in pages) {
      if (result == null || !scope.includes(host.id)) continue
      val live = shell(host.id) ?: continue
      val older = result.threads.associateBy { it.id }
      for (match in result.matches) {
        val ref = ThreadRef(host.id, match.threadId)
        val row = known[ref]
        val summary = live.threads[match.threadId.value] ?: older[match.threadId] ?: continue
        if (!ThreadListPresenter.isListed(summary) || summary.projectId != match.projectId) continue
        if (scope.project != null && match.projectId != scope.project) continue
        val project = row?.projectTitle ?: live.projects[match.projectId.value]?.title.orEmpty()
        val previous = found[ref]
        val hit = SearchHit(
          ref, row?.title ?: summary.title, project, host.label, match.snippet.takeIf { it.isNotBlank() }, match.messageId,
          maxOf(previous?.rank ?: 0, 2), match.quality ?: 0.0, match.hits ?: 0, summary.updatedAt.epochMs,
        )
        if (previous == null || previous.snippet == null || ranked.compare(hit, previous) < 0) found[ref] = hit
      }
    }
    return found.values.sortedWith(ranked)
  }
}
