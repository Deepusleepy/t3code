package dev.deepu.fast.core.present

import dev.deepu.fast.core.domain.SettledCursor
import dev.deepu.fast.core.domain.Timestamp
import dev.deepu.fast.core.domain.atOrAboveSettledCursor
import dev.deepu.fast.core.domain.settledCursorMax

internal class MultiHostMerger {
  private var lastHosts: List<HostListOutput> = emptyList()
  private var mergedSections = Array<PersistentSortedList<ThreadListRow>>(SECTION_COUNT) { PersistentSortedList.empty() }
  private var lastPublished: ThreadListModel = ThreadListModel.empty(Revisions.next())

  var lastFrontier: SettledCursor? = null
    private set

  var listedSettledCount: Int = 0
    private set

  fun reset() {
    lastHosts = emptyList()
    mergedSections = Array(SECTION_COUNT) { PersistentSortedList.empty() }
    lastFrontier = null
    listedSettledCount = 0
  }

  fun merge(hosts: List<HostListOutput>): ThreadListModel {
    val count = hosts.size
    if (count == 0) {
      reset()
      if (lastPublished.sections.totalSize != 0 || lastPublished.olderSettled != OlderSettledSummary.None) {
        lastPublished = ThreadListModel.empty(Revisions.next())
      }
      return lastPublished
    }
    if (count == 1) {
      val only = hosts[0]
      lastHosts = hosts
      mergedSections = only.persistentSections.copyOf()
      val frontier = if (!only.olderSettledFailed) only.olderSettledFrontier else null
      lastFrontier = frontier
      val settledFull = mergedSections[SETTLED_ORDINAL]
      val settledVisible = sliceSettled(settledFull, frontier)
      listedSettledCount = settledVisible.size
      if (settledVisible === settledFull) {
        lastPublished = only.model
        return only.model
      }
      val sectionLists = Array<List<ThreadListRow>>(SECTION_COUNT) { if (it == SETTLED_ORDINAL) settledVisible else mergedSections[it] }
      val next = ThreadListModel(Revisions.next(), ThreadListSections(sectionLists), only.model.anyTicking, only.model.olderSettled)
      lastPublished = next
      return next
    }

    var changedHostIndex = -1
    var multipleChanged = lastHosts.size != count
    if (!multipleChanged) {
      for (i in 0 until count) {
        if (hosts[i] !== lastHosts[i]) {
          if (changedHostIndex == -1) changedHostIndex = i else multipleChanged = true
        }
      }
      if (!multipleChanged && changedHostIndex == -1) return lastPublished
    }

    val nextSections = mergedSections.copyOf()
    if (!multipleChanged && changedHostIndex >= 0) {
      val prevHost = lastHosts[changedHostIndex]
      val nextHost = hosts[changedHostIndex]
      val consecutive = nextHost.basedOnRevision == prevHost.revision
      for (s in 0 until SECTION_COUNT) {
        val delta = if (consecutive) nextHost.deltas[s] else SectionDelta.Rebuilt
        nextSections[s] =
          when (delta) {
            SectionDelta.Unchanged -> mergedSections[s]
            is SectionDelta.Single -> {
              val cur = mergedSections[s]
              when {
                delta.removed != null && delta.added != null -> cur.replace(delta.removed, delta.added, ThreadListPresenter.ROW_ORDER)
                delta.removed != null -> cur.remove(delta.removed, ThreadListPresenter.ROW_ORDER)
                delta.added != null -> cur.insert(delta.added, ThreadListPresenter.ROW_ORDER)
                else -> cur
              }
            }
            SectionDelta.Rebuilt -> kWayMerge(hosts, s)
          }
      }
    } else {
      for (s in 0 until SECTION_COUNT) {
        nextSections[s] = kWayMerge(hosts, s)
      }
    }

    lastHosts = hosts
    mergedSections = nextSections

    var frontier: SettledCursor? = null
    var unloaded = 0
    var loading = false
    var failed = false
    var anyTicking = false
    for (i in 0 until count) {
      val host = hosts[i]
      if (host.model.anyTicking) anyTicking = true
      unloaded += maxOf(0, host.olderSettledTotalCount - host.loadedOlderSettledCount)
      if (host.olderSettledLoading) loading = true
      if (host.olderSettledFailed) failed = true
      val hf = host.olderSettledFrontier
      if (hf != null && !host.olderSettledFailed) {
        frontier = if (frontier == null) hf else settledCursorMax(frontier, hf)
      }
    }
    lastFrontier = frontier

    val settledFull = nextSections[SETTLED_ORDINAL]
    val settledVisible = sliceSettled(settledFull, frontier)
    listedSettledCount = settledVisible.size

    val sectionsObj =
      if (settledVisible === settledFull) ThreadListSections(nextSections)
      else ThreadListSections(Array<List<ThreadListRow>>(SECTION_COUNT) { if (it == SETTLED_ORDINAL) settledVisible else nextSections[it] })
    val summary =
      if (unloaded == 0 && frontier == null && !loading && !failed) OlderSettledSummary.None
      else OlderSettledSummary(unloadedCount = unloaded, hasMore = frontier != null || failed, loading = loading, failed = failed)
    val next = ThreadListModel(Revisions.next(), sectionsObj, anyTicking, summary)
    lastPublished = next
    return next
  }

  private fun sliceSettled(settled: PersistentSortedList<ThreadListRow>, frontier: SettledCursor?): List<ThreadListRow> {
    if (frontier == null || settled.isEmpty()) return settled
    val cut =
      settled.prefixCount { row ->
        val ms = row.settledAtEpochMs ?: row.updatedAtEpochMs
        atOrAboveSettledCursor(Timestamp(ms), row.ref.threadId, frontier)
      }
    return if (cut == settled.size) settled else if (cut == 0) emptyList() else settled.subList(0, cut)
  }

  private fun kWayMerge(hosts: List<HostListOutput>, sectionOrdinal: Int): PersistentSortedList<ThreadListRow> {
    var total = 0
    var nonEmptyCount = 0
    var singleNonEmpty: PersistentSortedList<ThreadListRow>? = null
    for (i in hosts.indices) {
      val part = hosts[i].persistentSections[sectionOrdinal]
      val len = part.size
      if (len > 0) {
        total += len
        nonEmptyCount++
        singleNonEmpty = part
      }
    }
    if (total == 0) return PersistentSortedList.empty()
    if (nonEmptyCount == 1) return singleNonEmpty!!

    val lists = ArrayList<PersistentSortedList<ThreadListRow>>(nonEmptyCount)
    for (i in hosts.indices) {
      val part = hosts[i].persistentSections[sectionOrdinal]
      if (part.isNotEmpty()) lists.add(part)
    }

    val out = ArrayList<ThreadListRow>(total)
    val k = lists.size
    val pos = IntArray(k)
    val cmp = ThreadListPresenter.ROW_ORDER
    if (k <= 4) {
      while (out.size < total) {
        var best = -1
        var bestRow: ThreadListRow? = null
        for (i in 0 until k) {
          val p = pos[i]
          val list = lists[i]
          if (p >= list.size) continue
          val row = list[p]
          if (bestRow == null || cmp.compare(row, bestRow) < 0) {
            best = i
            bestRow = row
          }
        }
        out.add(bestRow!!)
        pos[best]++
      }
    } else {
      val heap = IntArray(k) { it }
      var heapSize = k
      fun less(a: Int, b: Int): Boolean = cmp.compare(lists[a][pos[a]], lists[b][pos[b]]) < 0
      fun siftDown(start: Int) {
        var i = start
        val item = heap[i]
        while (true) {
          val left = (i shl 1) + 1
          if (left >= heapSize) break
          var smallest = left
          val right = left + 1
          if (right < heapSize && less(heap[right], heap[left])) smallest = right
          if (!less(heap[smallest], item)) break
          heap[i] = heap[smallest]
          i = smallest
        }
        heap[i] = item
      }
      for (i in (heapSize ushr 1) - 1 downTo 0) siftDown(i)
      while (heapSize > 0) {
        val top = heap[0]
        val list = lists[top]
        out.add(list[pos[top]++])
        if (pos[top] < list.size) {
          siftDown(0)
        } else {
          heapSize--
          if (heapSize > 0) {
            heap[0] = heap[heapSize]
            siftDown(0)
          }
        }
      }
    }
    return PersistentSortedList.fromSorted(out)
  }

  private companion object {
    const val SECTION_COUNT = 6
    val SETTLED_ORDINAL = ThreadListSection.Settled.ordinal
  }
}
