package dev.deepu.fast.core.present

import dev.deepu.fast.core.EnvironmentId
import dev.deepu.fast.core.ProjectId
import dev.deepu.fast.core.ThreadId
import dev.deepu.fast.core.ThreadRef
import dev.deepu.fast.core.domain.RequestKind
import dev.deepu.fast.core.domain.RunStatus
import dev.deepu.fast.core.domain.Seq
import dev.deepu.fast.core.domain.SettledCursor
import dev.deepu.fast.core.domain.SettledOverride
import dev.deepu.fast.core.domain.ShellState
import dev.deepu.fast.core.domain.ThreadSummary
import dev.deepu.fast.core.domain.Timestamp
import dev.deepu.fast.core.domain.isOlderSettledThread
import dev.deepu.fast.core.outbox.OperationKind
import dev.deepu.fast.core.outbox.Receipt
import dev.deepu.fast.core.outbox.ReceiptStatus
import dev.deepu.fast.core.present.derive.msOrNull

internal class ThreadListPresenter(private val environment: EnvironmentId, private val environmentLabel: String?) {
  private class Held(
    val summary: ThreadSummary?,
    val projectTitle: String,
    val unsent: Boolean,
    val woke: Boolean,
    val childSignal: Boolean,
    val patches: List<RowPatch>?,
    val isOlderSettled: Boolean,
    val row: ThreadListRow,
  )

  private var held: HashMap<String, Held>? = null
  private val sections = Array<PersistentSortedList<ThreadListRow>>(SECTION_COUNT) { PersistentSortedList.empty() }
  private var snoozedDeadlines: HashMap<String, Long>? = null
  private var childSignaledParent: HashMap<String, String>? = null
  private var parentChildCount: HashMap<String, Int>? = null
  private var unlistedQuestionByParent: HashMap<String, HashSet<String>>? = null
  private var extraApplied: HashMap<String, ThreadSummary>? = null
  private var tickingCount = 0
  private var olderSettledLoaded = 0

  private var lastState: ShellState? = null
  private var lastExtraVersion = -1L
  private var lastReceiptsEmpty = true
  private var lastUnsent: Set<String> = emptySet()
  private var lastPatches: List<RowPatch> = emptyList()
  private var lastPatched: Map<String, List<RowPatch>>? = null
  private var lastOlderBefore: Timestamp = Timestamp.None
  private var lastOlderTotal = 0
  private var lastOlderFrontier: SettledCursor? = null
  private var lastOlderLoading = false
  private var lastOlderFailed = false
  private var presentedOnce = false
  private var cachedOutput: HostListOutput? = null

  var nextFlipAtMs: Long? = null
    private set

  fun present(state: ShellState?, receipts: Collection<Receipt>, nowMs: Long, patches: List<RowPatch> = emptyList()): List<ThreadListRow> =
    presentOutput(state, receipts, nowMs, patches).model.rows

  fun presentOutput(
    state: ShellState?,
    receipts: Collection<Receipt>,
    nowMs: Long,
    patches: List<RowPatch> = emptyList(),
    extraSettled: Map<String, ThreadSummary> = emptyMap(),
    extraVersion: Long = 0L,
    olderBefore: Timestamp = state?.olderSettled?.before ?: Timestamp.None,
    olderTotalCount: Int = state?.olderSettled?.countsByProject?.values?.sum() ?: 0,
    olderFrontier: SettledCursor? = null,
    olderLoading: Boolean = false,
    olderFailed: Boolean = false,
  ): HostListOutput {
    val flipDue = nextFlipAtMs?.let { nowMs >= it } == true
    val receiptsEmpty = receipts.isEmpty()
    val patchesSame = patches === lastPatches || (patches.isEmpty() && lastPatches.isEmpty()) || patches == lastPatches
    val olderMetaSame =
      olderBefore == lastOlderBefore &&
        olderTotalCount == lastOlderTotal &&
        olderFrontier == lastOlderFrontier &&
        olderLoading == lastOlderLoading &&
        olderFailed == lastOlderFailed

    if (
      presentedOnce &&
        state === lastState &&
        receiptsEmpty &&
        lastReceiptsEmpty &&
        !flipDue &&
        extraVersion == lastExtraVersion &&
        patchesSame &&
        olderMetaSame
    ) {
      return cachedOutput!!
    }

    val prevState = lastState
    val cursor = state?.cursor ?: Seq.None
    val patched = if (patches.isEmpty()) null else byThread(patches, cursor)
    val patchedSame = patched == lastPatched

    if (
      presentedOnce &&
        state != null &&
        prevState != null &&
        state.threads === prevState.threads &&
        state.projects === prevState.projects &&
        receiptsEmpty &&
        lastReceiptsEmpty &&
        !flipDue &&
        extraVersion == lastExtraVersion &&
        patchedSame &&
        olderBefore == lastOlderBefore
    ) {
      lastState = state
      lastPatches = if (patches.isEmpty()) emptyList() else patches.toList()
      if (olderMetaSame) return cachedOutput!!
      return publishSameSections(olderBefore, olderTotalCount, olderFrontier, olderLoading, olderFailed)
    }

    if (
      presentedOnce &&
        state != null &&
        prevState != null &&
        olderBefore == lastOlderBefore &&
        state.projects === prevState.projects &&
        receiptsEmpty &&
        lastReceiptsEmpty &&
        !flipDue &&
        extraVersion == lastExtraVersion &&
        patchedSame &&
        childSignaledParent.isNullOrEmpty() &&
        unlistedQuestionByParent.isNullOrEmpty()
    ) {
      var firstId: String? = null
      var secondSeen = false
      val canDiff =
        state.threads.forEachPutSince(prevState.threads) { id ->
          if (firstId == null) firstId = id else if (firstId != id) secondSeen = true
        }
      if (canDiff && !secondSeen) {
        val singleId = firstId
        if (singleId == null) {
          lastState = state
          lastPatches = if (patches.isEmpty()) emptyList() else patches.toList()
          return if (olderMetaSame) cachedOutput!! else publishSameSections(olderBefore, olderTotalCount, olderFrontier, olderLoading, olderFailed)
        }
        val nextSummary = state.threads[singleId]
        val isUnlistedChild = nextSummary != null && !nextSummary.lineage.listed
        if (!isUnlistedChild) {
          val deltas = Array<SectionDelta>(SECTION_COUNT) { SectionDelta.Unchanged }
          val changed = updateSingleThread(singleId, state, extraSettled, patched, emptySet(), nowMs, olderBefore, deltas)
          lastState = state
          lastPatches = if (patches.isEmpty()) emptyList() else patches.toList()
          if (!changed && olderMetaSame) return cachedOutput!!
          return publishSections(deltas, olderBefore, olderTotalCount, olderFrontier, olderLoading, olderFailed)
        }
      }
    }

    val unsent =
      if (receiptsEmpty) emptySet()
      else HashSet<String>(receipts.size * 2).also { set -> for (receipt in receipts) if (isUnsent(receipt)) set.add(receipt.thread.value) }

    if (presentedOnce && state != null && prevState != null && olderBefore == lastOlderBefore) {
      val incremental =
        tryIncremental(
          state = state,
          prevState = prevState,
          unsent = unsent,
          patched = patched,
          extraSettled = extraSettled,
          extraVersion = extraVersion,
          flipDue = flipDue,
          nowMs = nowMs,
          olderBefore = olderBefore,
          olderTotalCount = olderTotalCount,
          olderFrontier = olderFrontier,
          olderLoading = olderLoading,
          olderFailed = olderFailed,
          patches = patches,
          receiptsEmpty = receiptsEmpty,
          olderMetaSame = olderMetaSame,
        )
      if (incremental != null) return incremental
    }

    return fullRebuild(
      state = state,
      unsent = unsent,
      receiptsEmpty = receiptsEmpty,
      patches = patches,
      patched = patched,
      extraSettled = extraSettled,
      extraVersion = extraVersion,
      nowMs = nowMs,
      olderBefore = olderBefore,
      olderTotalCount = olderTotalCount,
      olderFrontier = olderFrontier,
      olderLoading = olderLoading,
      olderFailed = olderFailed,
    )
  }

  private fun tryIncremental(
    state: ShellState,
    prevState: ShellState,
    unsent: Set<String>,
    patched: Map<String, List<RowPatch>>?,
    extraSettled: Map<String, ThreadSummary>,
    extraVersion: Long,
    flipDue: Boolean,
    nowMs: Long,
    olderBefore: Timestamp,
    olderTotalCount: Int,
    olderFrontier: SettledCursor?,
    olderLoading: Boolean,
    olderFailed: Boolean,
    patches: List<RowPatch>,
    receiptsEmpty: Boolean,
    olderMetaSame: Boolean,
  ): HostListOutput? {
    val dirty = HashSet<String>(8)
    if (state.threads !== prevState.threads) {
      val ok = state.threads.forEachPutSince(prevState.threads) { dirty.add(it) }
      if (!ok) return null
    }
    if (state.projects !== prevState.projects) {
      val renamedProjects = HashSet<String>(4)
      val ok =
        state.projects.forEachPutSince(prevState.projects) { pid ->
          if (state.projects[pid]?.title != prevState.projects[pid]?.title) renamedProjects.add(pid)
        }
      if (!ok) return null
      if (renamedProjects.isNotEmpty()) {
        held?.forEach { (id, entry) ->
          val pid = entry.summary?.projectId?.value ?: return@forEach
          if (pid in renamedProjects) dirty.add(id)
        }
      }
    }
    if (flipDue) {
      snoozedDeadlines?.forEach { (id, until) ->
        if (until <= nowMs) dirty.add(id)
      }
    }
    if (unsent != lastUnsent) {
      for (id in lastUnsent) if (id !in unsent) dirty.add(id)
      for (id in unsent) if (id !in lastUnsent) dirty.add(id)
    }
    if (patched != lastPatched) {
      lastPatched?.keys?.let(dirty::addAll)
      patched?.keys?.let(dirty::addAll)
    }
    if (extraVersion != lastExtraVersion) {
      val prevExtra = extraApplied
      for ((id, summary) in extraSettled) {
        if (prevExtra?.get(id) !== summary) dirty.add(id)
      }
      if (prevExtra != null && prevExtra.isNotEmpty()) {
        for (id in prevExtra.keys) {
          if (id !in extraSettled) dirty.add(id)
        }
      }
      if (extraSettled.isEmpty()) {
        extraApplied?.clear()
      } else {
        val map = extraApplied ?: HashMap<String, ThreadSummary>(extraSettled.size * 2).also { extraApplied = it }
        map.clear()
        map.putAll(extraSettled)
      }
    }

    if (dirty.isNotEmpty()) {
      var affectedParents: HashSet<String>? = null
      var toCheckChildren: ArrayList<String>? = null
      val signaled = childSignaledParent
      val questions = unlistedQuestionByParent
      for (id in dirty) {
        val nextSummary = state.threads[id]
        if ((signaled != null && id in signaled) || (nextSummary != null && !nextSummary.lineage.listed)) {
          val set = affectedParents ?: HashSet<String>(4).also { affectedParents = it }
          updateChildSignal(id, nextSummary, state, set)
        }
        if (questions != null) {
          val prevParent = prevState.threads[id]
          if (nextSummary != null && prevParent != null && isLiveRun(nextSummary) != isLiveRun(prevParent)) {
            questions[id]?.let { list -> (toCheckChildren ?: ArrayList<String>(4).also { toCheckChildren = it }).addAll(list) }
          }
        }
      }
      toCheckChildren?.let { children ->
        val set = affectedParents ?: HashSet<String>(4).also { affectedParents = it }
        for (childId in children) updateChildSignal(childId, state.threads[childId], state, set)
      }
      affectedParents?.let(dirty::addAll)
    }

    val deltas = Array<SectionDelta>(SECTION_COUNT) { SectionDelta.Unchanged }
    var changed = false
    for (id in dirty) {
      if (updateSingleThread(id, state, extraSettled, patched, unsent, nowMs, olderBefore, deltas)) changed = true
    }

    lastState = state
    lastExtraVersion = extraVersion
    lastReceiptsEmpty = receiptsEmpty
    lastUnsent = unsent
    lastPatches = if (patches.isEmpty()) emptyList() else patches.toList()
    lastPatched = patched

    if (!changed && olderMetaSame) return cachedOutput!!
    return publishSections(deltas, olderBefore, olderTotalCount, olderFrontier, olderLoading, olderFailed)
  }

  private fun updateChildSignal(childId: String, child: ThreadSummary?, state: ShellState, affectedParents: MutableSet<String>) {
    val prevParent = childSignaledParent?.remove(childId)
    if (prevParent != null) {
      val counts = parentChildCount
      val nextCount = (counts?.get(prevParent) ?: 1) - 1
      if (nextCount <= 0) counts?.remove(prevParent) else counts?.put(prevParent, nextCount)
      if (nextCount <= 0) affectedParents.add(prevParent)
    }
    unlistedQuestionByParent?.let { questions ->
      val iter = questions.entries.iterator()
      while (iter.hasNext()) {
        val entry = iter.next()
        if (entry.value.remove(childId) && entry.value.isEmpty()) iter.remove()
      }
    }
    if (child == null || child.lineage.listed || child.archivedAt.epochMs != Timestamp.ABSENT || child.deletedAt.epochMs != Timestamp.ABSENT) return
    val kind = child.pendingRequest?.kind
    val hasApproval = kind != null && kind != RequestKind.UserInput && kind != RequestKind.AuthRefresh
    val hasUserInput = kind == RequestKind.UserInput || child.backgroundTaskNeedsUser
    if (!hasApproval && !hasUserInput) return
    val directParent = child.lineage.parent ?: return
    if (!hasApproval) {
      val questions = unlistedQuestionByParent ?: HashMap<String, HashSet<String>>(4).also { unlistedQuestionByParent = it }
      questions.getOrPut(directParent.value) { HashSet(2) }.add(childId)
    }
    val target = resolveListedAncestor(child, hasApproval, state) ?: return
    val signaled = childSignaledParent ?: HashMap<String, String>(4).also { childSignaledParent = it }
    signaled[childId] = target
    val counts = parentChildCount ?: HashMap<String, Int>(4).also { parentChildCount = it }
    val nextCount = (counts[target] ?: 0) + 1
    counts[target] = nextCount
    if (nextCount == 1) affectedParents.add(target)
  }

  private fun resolveListedAncestor(child: ThreadSummary, hasApproval: Boolean, state: ShellState): String? {
    var parentId = child.lineage.parent ?: return null
    var steps = 0
    while (steps < 16) {
      steps++
      val parent = state.threads[parentId.value] ?: return null
      if (!hasApproval && isLiveRun(parent)) return null
      if (parent.lineage.listed) return parentId.value
      parentId = parent.lineage.parent ?: return null
    }
    return null
  }

  private fun updateSingleThread(
    id: String,
    state: ShellState,
    extraSettled: Map<String, ThreadSummary>,
    patched: Map<String, List<RowPatch>>?,
    unsent: Set<String>,
    nowMs: Long,
    olderBefore: Timestamp,
    deltas: Array<SectionDelta>,
  ): Boolean {
    val heldMap = held!!
    val prior = heldMap[id]
    val mine = patched?.get(id)
    val rawSummary = state.threads[id] ?: extraSettled[id]
    val summary = rawSummary?.takeIf(::isListed)
    val isUnsent = id in unsent

    val nextEntry: Held? =
      when {
        mine != null && hasHide(mine) -> null
        summary != null -> {
          val projectTitle = state.projects[summary.projectId.value]?.title.orEmpty()
          val childSignal = (parentChildCount?.get(id) ?: 0) > 0
          val snoozedUntil = summary.snoozedUntil.msOrNull()
          val raised = snoozedUntil != null && raisedHand(summary, childSignal)
          val woke = snoozedUntil != null && (raised || snoozedUntil <= nowMs)
          val older = isOlderSettledThread(summary, olderBefore)
          if (
            prior != null &&
              (prior.summary === summary || prior.summary == summary) &&
              prior.projectTitle == projectTitle &&
              prior.unsent == isUnsent &&
              prior.woke == woke &&
              prior.childSignal == childSignal &&
              prior.isOlderSettled == older
          ) {
            if (prior.patches == mine) prior
            else Held(summary, projectTitle, isUnsent, woke, childSignal, mine, older, prior.row.repatched(summary.title, mine))
          } else {
            Held(summary, projectTitle, isUnsent, woke, childSignal, mine, older, row(summary, projectTitle, isUnsent, nowMs, childSignal).patchedBy(mine))
          }
        }
        mine != null -> {
          val show = mine.firstNotNullOfOrNull { (it.effect as? RowEffect.Show)?.summary }
          if (show == null) null
          else {
            val projectTitle = state.projects[show.projectId.value]?.title.orEmpty()
            val older = isOlderSettledThread(show, olderBefore)
            if (prior != null && prior.summary === show && prior.projectTitle == projectTitle && prior.patches == mine && prior.isOlderSettled == older) prior
            else Held(show, projectTitle, false, false, false, mine, older, row(show, projectTitle, false, nowMs, false).patchedBy(mine))
          }
        }
        isUnsent -> {
          if (prior != null && prior.summary == null) prior
          else Held(null, "", true, false, false, null, false, unsentOnly(ThreadId(id)))
        }
        else -> null
      }

    val nextDeadline = nextEntry?.let { deadlineOf(it.summary, it.childSignal, nowMs) }
    val prevDeadline = snoozedDeadlines?.get(id)
    if (nextDeadline != prevDeadline) {
      if (nextDeadline == null) snoozedDeadlines?.remove(id)
      else (snoozedDeadlines ?: HashMap<String, Long>(4).also { snoozedDeadlines = it })[id] = nextDeadline
      recomputeNextFlip(prevDeadline, nextDeadline)
    }

    if (nextEntry === prior) return false
    if (prior != null && nextEntry != null && prior.row == nextEntry.row && prior.isOlderSettled == nextEntry.isOlderSettled) {
      heldMap[id] = nextEntry
      return false
    }

    if (prior != null) {
      if (prior.row.status.ticks()) tickingCount--
      if (prior.isOlderSettled) olderSettledLoaded--
    }
    if (nextEntry != null) {
      if (nextEntry.row.status.ticks()) tickingCount++
      if (nextEntry.isOlderSettled) olderSettledLoaded++
    }

    if (nextEntry == null) {
      heldMap.remove(id)
      val oldRow = prior!!.row
      val sec = oldRow.section.ordinal
      sections[sec] = sections[sec].remove(oldRow, ROW_ORDER)
      recordDelta(deltas, sec, oldRow, null)
    } else if (prior == null) {
      heldMap[id] = nextEntry
      val newRow = nextEntry.row
      val sec = newRow.section.ordinal
      sections[sec] = sections[sec].insert(newRow, ROW_ORDER)
      recordDelta(deltas, sec, null, newRow)
    } else {
      heldMap[id] = nextEntry
      val oldRow = prior.row
      val newRow = nextEntry.row
      val oldSec = oldRow.section.ordinal
      val newSec = newRow.section.ordinal
      if (oldSec == newSec) {
        sections[oldSec] = sections[oldSec].replace(oldRow, newRow, ROW_ORDER)
        recordDelta(deltas, oldSec, oldRow, newRow)
      } else {
        sections[oldSec] = sections[oldSec].remove(oldRow, ROW_ORDER)
        recordDelta(deltas, oldSec, oldRow, null)
        sections[newSec] = sections[newSec].insert(newRow, ROW_ORDER)
        recordDelta(deltas, newSec, null, newRow)
      }
    }
    return true
  }

  private fun fullRebuild(
    state: ShellState?,
    unsent: Set<String>,
    receiptsEmpty: Boolean,
    patches: List<RowPatch>,
    patched: Map<String, List<RowPatch>>?,
    extraSettled: Map<String, ThreadSummary>,
    extraVersion: Long,
    nowMs: Long,
    olderBefore: Timestamp,
    olderTotalCount: Int,
    olderFrontier: SettledCursor?,
    olderLoading: Boolean,
    olderFailed: Boolean,
  ): HostListOutput {
    val prevHeld = held
    val expectedSize = (state?.threads?.size ?: 0) + extraSettled.size
    val nextHeld = HashMap<String, Held>(maxOf(16, expectedSize * 4 / 3 + 2))
    held = nextHeld
    snoozedDeadlines?.clear()
    childSignaledParent?.clear()
    parentChildCount?.clear()
    unlistedQuestionByParent?.clear()
    if (extraSettled.isEmpty()) {
      extraApplied?.clear()
    } else {
      val map = extraApplied ?: HashMap<String, ThreadSummary>(extraSettled.size * 2).also { extraApplied = it }
      map.clear()
      map.putAll(extraSettled)
    }
    tickingCount = 0
    olderSettledLoaded = 0

    val buckets = arrayOfNulls<ArrayList<ThreadListRow>>(SECTION_COUNT)
    var unlistedChildren: ArrayList<ThreadSummary>? = null
    var flip: Long? = null
    var changed = false

    fun addRowToBucket(r: ThreadListRow) {
      val ord = r.section.ordinal
      val list = buckets[ord] ?: ArrayList<ThreadListRow>(8).also { buckets[ord] = it }
      list.add(r)
    }

    fun acceptSummary(summary: ThreadSummary, childSignal: Boolean) {
      if (!isListed(summary)) return
      val id = summary.id.value
      val mine = patched?.get(id)
      if (mine != null && hasHide(mine)) return
      val projectTitle = state?.projects?.get(summary.projectId.value)?.title.orEmpty()
      val snoozedUntil = summary.snoozedUntil.msOrNull()
      val raised = snoozedUntil != null && raisedHand(summary, childSignal)
      if (snoozedUntil != null && snoozedUntil > nowMs && !raised && !isIndefiniteSnooze(snoozedUntil)) {
        (snoozedDeadlines ?: HashMap<String, Long>(4).also { snoozedDeadlines = it })[id] = snoozedUntil
        if (flip == null || snoozedUntil < flip!!) flip = snoozedUntil
      }
      val woke = snoozedUntil != null && (raised || snoozedUntil <= nowMs)
      val isUnsent = id in unsent
      val older = isOlderSettledThread(summary, olderBefore)
      val prior = prevHeld?.get(id)
      val keep =
        prior != null &&
          (prior.summary === summary || prior.summary == summary) &&
          prior.projectTitle == projectTitle &&
          prior.unsent == isUnsent &&
          prior.woke == woke &&
          prior.childSignal == childSignal &&
          prior.isOlderSettled == older &&
          prior.patches == mine
      val entry =
        if (keep) prior!!
        else Held(summary, projectTitle, isUnsent, woke, childSignal, mine, older, row(summary, projectTitle, isUnsent, nowMs, childSignal).patchedBy(mine)).also { changed = true }
      nextHeld[id] = entry
      if (entry.row.status.ticks()) tickingCount++
      if (older) olderSettledLoaded++
      addRowToBucket(entry.row)
    }

    state?.threads?.forEach { thread ->
      if (!thread.lineage.listed) {
        if (thread.archivedAt.epochMs == Timestamp.ABSENT && thread.deletedAt.epochMs == Timestamp.ABSENT) {
          val kind = thread.pendingRequest?.kind
          val hasApproval = kind != null && kind != RequestKind.UserInput && kind != RequestKind.AuthRefresh
          val hasUserInput = kind == RequestKind.UserInput || thread.backgroundTaskNeedsUser
          if (hasApproval || hasUserInput) {
            (unlistedChildren ?: ArrayList<ThreadSummary>(4).also { unlistedChildren = it }).add(thread)
          }
        }
        return@forEach
      }
      acceptSummary(thread, childSignal = false)
    }
    if (unlistedChildren != null && state != null) {
      val affected = HashSet<String>(4)
      for (child in unlistedChildren!!) {
        updateChildSignal(child.id.value, child, state, affected)
      }
      for (parentId in affected) {
        val existing = nextHeld[parentId] ?: continue
        val summary = existing.summary ?: continue
        val oldRow = existing.row
        buckets[oldRow.section.ordinal]?.remove(oldRow)
        if (oldRow.status.ticks()) tickingCount--
        if (existing.isOlderSettled) olderSettledLoaded--
        snoozedDeadlines?.remove(parentId)
        acceptSummary(summary, childSignal = (parentChildCount?.get(parentId) ?: 0) > 0)
      }
      flip = null
      snoozedDeadlines?.values?.forEach { until -> if (flip == null || until < flip!!) flip = until }
    }
    if (extraSettled.isNotEmpty()) {
      for ((id, summary) in extraSettled) {
        if (state?.threads?.get(id) != null || id in nextHeld) continue
        acceptSummary(summary, childSignal = false)
      }
    }
    patched?.forEach { (id, mine) ->
      if (id in nextHeld || hasHide(mine)) return@forEach
      val summary = mine.firstNotNullOfOrNull { (it.effect as? RowEffect.Show)?.summary } ?: return@forEach
      val projectTitle = state?.projects?.get(summary.projectId.value)?.title.orEmpty()
      val older = isOlderSettledThread(summary, olderBefore)
      val prior = prevHeld?.get(id)
      val keep = prior != null && prior.summary === summary && prior.projectTitle == projectTitle && prior.patches == mine && prior.isOlderSettled == older
      val entry =
        if (keep) prior!!
        else Held(summary, projectTitle, false, false, false, mine, older, row(summary, projectTitle, false, nowMs, false).patchedBy(mine)).also { changed = true }
      nextHeld[id] = entry
      if (entry.row.status.ticks()) tickingCount++
      if (older) olderSettledLoaded++
      addRowToBucket(entry.row)
    }
    for (id in unsent) {
      if (id in nextHeld) continue
      val prior = prevHeld?.get(id)
      val entry = if (prior != null && prior.summary == null) prior else Held(null, "", true, false, false, null, false, unsentOnly(ThreadId(id))).also { changed = true }
      nextHeld[id] = entry
      addRowToBucket(entry.row)
    }

    nextFlipAtMs = flip
    presentedOnce = true
    lastState = state
    lastExtraVersion = extraVersion
    lastReceiptsEmpty = receiptsEmpty
    lastUnsent = unsent
    lastPatches = if (patches.isEmpty()) emptyList() else patches.toList()
    lastPatched = patched

    val olderMetaSame =
      olderBefore == lastOlderBefore &&
        olderTotalCount == lastOlderTotal &&
        olderFrontier == lastOlderFrontier &&
        olderLoading == lastOlderLoading &&
        olderFailed == lastOlderFailed

    if (!changed && prevHeld != null && nextHeld.size == prevHeld.size && cachedOutput != null) {
      return if (olderMetaSame) cachedOutput!! else publishSameSections(olderBefore, olderTotalCount, olderFrontier, olderLoading, olderFailed)
    }

    if (cachedOutput == null) {
      for (s in 0 until SECTION_COUNT) {
        val bucket = buckets[s]
        sections[s] =
          if (bucket == null || bucket.isEmpty()) PersistentSortedList.empty()
          else {
            if (bucket.size > 1) bucket.sortWith(ROW_ORDER)
            PersistentSortedList.fromSorted(bucket)
          }
      }
      return publishSections(REBUILT_DELTAS, olderBefore, olderTotalCount, olderFrontier, olderLoading, olderFailed)
    }

    val deltas = Array<SectionDelta>(SECTION_COUNT) { SectionDelta.Unchanged }
    for (s in 0 until SECTION_COUNT) {
      val bucket = buckets[s]
      val nextList =
        if (bucket == null || bucket.isEmpty()) PersistentSortedList.empty()
        else {
          if (bucket.size > 1) bucket.sortWith(ROW_ORDER)
          PersistentSortedList.fromSorted(bucket)
        }
      val prevList = sections[s]
      if (prevList.size == nextList.size && (prevList === nextList || prevList == nextList)) {
        deltas[s] = SectionDelta.Unchanged
      } else {
        sections[s] = nextList
        deltas[s] = SectionDelta.Rebuilt
      }
    }

    if (olderMetaSame && deltas.all { it === SectionDelta.Unchanged }) {
      return cachedOutput!!
    }
    return publishSections(deltas, olderBefore, olderTotalCount, olderFrontier, olderLoading, olderFailed)
  }

  private fun publishSameSections(
    olderBefore: Timestamp,
    olderTotalCount: Int,
    olderFrontier: SettledCursor?,
    olderLoading: Boolean,
    olderFailed: Boolean,
  ): HostListOutput = publishSections(UNCHANGED_DELTAS, olderBefore, olderTotalCount, olderFrontier, olderLoading, olderFailed)

  private fun publishSections(
    deltas: Array<SectionDelta>,
    olderBefore: Timestamp,
    olderTotalCount: Int,
    olderFrontier: SettledCursor?,
    olderLoading: Boolean,
    olderFailed: Boolean,
  ): HostListOutput {
    lastOlderBefore = olderBefore
    lastOlderTotal = olderTotalCount
    lastOlderFrontier = olderFrontier
    lastOlderLoading = olderLoading
    lastOlderFailed = olderFailed

    val snapshot = sections.copyOf()
    val unloaded = maxOf(0, olderTotalCount - olderSettledLoaded)
    val summary =
      if (unloaded == 0 && olderFrontier == null && !olderLoading && !olderFailed) OlderSettledSummary.None
      else OlderSettledSummary(unloadedCount = unloaded, hasMore = olderFrontier != null || olderFailed, loading = olderLoading, failed = olderFailed)
    val rev = Revisions.next()
    val prevRev = cachedOutput?.revision ?: 0L
    val model = ThreadListModel(rev, ThreadListSections(snapshot), tickingCount > 0, summary)
    val out =
      HostListOutput(
        revision = rev,
        basedOnRevision = prevRev,
        model = model,
        persistentSections = snapshot,
        deltas = deltas,
        olderSettledBefore = olderBefore,
        olderSettledTotalCount = olderTotalCount,
        loadedOlderSettledCount = olderSettledLoaded,
        olderSettledFrontier = olderFrontier,
        olderSettledLoading = olderLoading,
        olderSettledFailed = olderFailed,
      )
    cachedOutput = out
    return out
  }

  private fun deadlineOf(summary: ThreadSummary?, childSignal: Boolean, nowMs: Long): Long? {
    if (summary == null) return null
    val until = summary.snoozedUntil.msOrNull() ?: return null
    if (until <= nowMs || isIndefiniteSnooze(until) || raisedHand(summary, childSignal)) return null
    return until
  }

  private fun recomputeNextFlip(prevDeadline: Long?, nextDeadline: Long?) {
    val cur = nextFlipAtMs
    if (nextDeadline != null && (cur == null || nextDeadline < cur)) {
      nextFlipAtMs = nextDeadline
      return
    }
    if (prevDeadline != null && prevDeadline == cur) {
      var min: Long? = null
      snoozedDeadlines?.values?.forEach { v -> if (min == null || v < min!!) min = v }
      nextFlipAtMs = min
    }
  }

  private fun recordDelta(deltas: Array<SectionDelta>, section: Int, removed: ThreadListRow?, added: ThreadListRow?) {
    val current = deltas[section]
    deltas[section] =
      when (current) {
        SectionDelta.Unchanged -> SectionDelta.Single(removed, added)
        else -> SectionDelta.Rebuilt
      }
  }

  private fun hasHide(mine: List<RowPatch>): Boolean {
    for (patch in mine) if (patch.effect === RowEffect.Hide) return true
    return false
  }

  fun rowOf(summary: ThreadSummary, projectTitle: String, nowMs: Long): ThreadListRow = row(summary, projectTitle, false, nowMs, false)

  private fun byThread(patches: List<RowPatch>, cursor: Seq): Map<String, List<RowPatch>>? {
    if (patches.isEmpty()) return null
    var out: HashMap<String, List<RowPatch>>? = null
    for (patch in patches) {
      if (!patch.shownAt(cursor)) continue
      val map = out ?: HashMap<String, List<RowPatch>>().also { out = it }
      map[patch.thread.value] = map[patch.thread.value].orEmpty() + patch
    }
    return out
  }

  private fun ThreadListRow.patchedBy(mine: List<RowPatch>?): ThreadListRow {
    if (mine == null) return this
    val title = mine.lastOrNull { it.effect is RowEffect.Title }?.let { (it.effect as RowEffect.Title).title } ?: title
    return copy(title = title, pending = mine.any { !it.accepted })
  }

  private fun ThreadListRow.repatched(baseTitle: String?, mine: List<RowPatch>?): ThreadListRow {
    if (mine == null) return if (title == baseTitle && !pending) this else copy(title = baseTitle, pending = false)
    val nextTitle = mine.lastOrNull { it.effect is RowEffect.Title }?.let { (it.effect as RowEffect.Title).title } ?: baseTitle
    val nextPending = mine.any { !it.accepted }
    return if (title == nextTitle && pending == nextPending) this else copy(title = nextTitle, pending = nextPending)
  }

  private fun isUnsent(receipt: Receipt): Boolean =
    receipt.kind is OperationKind.Message && receipt.status != ReceiptStatus.Echoed && receipt.status != ReceiptStatus.Accepted

  private fun unsentOnly(thread: ThreadId): ThreadListRow =
    ThreadListRow(
      ref = ThreadRef(environment, thread),
      section = ThreadListSection.Unsent,
      sortKey = ascending(0) + "\u0000" + thread.value,
      title = null,
      projectId = ProjectId(""),
      projectTitle = "",
      environmentLabel = environmentLabel,
      providerInstanceId = null,
      providerLabel = null,
      status = RowStatus.Idle,
      statusSinceEpochMs = null,
      updatedAtEpochMs = 0,
      settledAtEpochMs = null,
      snoozedUntilEpochMs = null,
      pinned = false,
      unread = false,
      errorText = null,
      groupName = null,
      previewText = null,
      onHost = false,
    )

  private fun row(thread: ThreadSummary, projectTitle: String, unsent: Boolean, nowMs: Long, childSignal: Boolean): ThreadListRow {
    val status = status(thread, nowMs, childSignal)
    val pinned = thread.pinnedAt.epochMs != Timestamp.ABSENT
    val snoozedUntil = thread.snoozedUntil.msOrNull()
    val snoozed = snoozedUntil != null && snoozedUntil > nowMs && !raisedHand(thread, childSignal)
    val settledAt = thread.settledAt.msOrNull()
    val settled = isSettled(thread)
    val working = status == RowStatus.Working || status == RowStatus.Preparing || status == RowStatus.Waiting
    val section =
      when {
        unsent -> ThreadListSection.Unsent
        snoozed -> ThreadListSection.Snoozed
        settled -> ThreadListSection.Settled
        pinned -> ThreadListSection.Pinned
        working -> ThreadListSection.Working
        else -> ThreadListSection.Active
      }
    val createdAt = thread.createdAt.msOrNull() ?: 0L
    val updatedAt = thread.updatedAt.msOrNull() ?: createdAt
    val unsettledAt = thread.unsettledAt.msOrNull() ?: 0L
    val sortKey =
      when (section) {
        ThreadListSection.Pinned ->
          thread.pinOrderKey?.let { "0$it\u0000${thread.id.value}" } ?: prefixedSortKey('0', Long.MAX_VALUE - (thread.pinnedAt.msOrNull() ?: 0L), thread.id.value)
        ThreadListSection.Active ->
          thread.activeOrderKey?.let { "0$it\u0000${thread.id.value}" } ?: prefixedSortKey('1', Long.MAX_VALUE - maxOf(createdAt, unsettledAt), thread.id.value)
        ThreadListSection.Working -> sortKey(Long.MAX_VALUE - (thread.latestUserMessageAt.msOrNull() ?: updatedAt), thread.id.value)
        ThreadListSection.Snoozed -> sortKey(snoozedUntil ?: 0L, thread.id.value)
        ThreadListSection.Settled -> sortKey(Long.MAX_VALUE - (settledAt ?: updatedAt), thread.id.value)
        ThreadListSection.Unsent -> sortKey(createdAt, thread.id.value)
      }
    val unread = status == RowStatus.Done || status == RowStatus.Woke || (status == RowStatus.Failed && unseenFailure(thread))
    return ThreadListRow(
      ref = ThreadRef(environment, thread.id),
      section = section,
      sortKey = sortKey,
      title = thread.title,
      projectId = thread.projectId,
      projectTitle = projectTitle,
      environmentLabel = environmentLabel,
      providerInstanceId = thread.providerInstanceId,
      providerLabel = thread.model,
      status = status,
      statusSinceEpochMs = statusSince(thread, status),
      updatedAtEpochMs = updatedAt,
      settledAtEpochMs = settledAt,
      snoozedUntilEpochMs = snoozedUntil?.takeIf { snoozed },
      pinned = pinned,
      unread = unread,
      errorText = if (status == RowStatus.Failed || status == RowStatus.Limited) thread.lastError else null,
      groupName = thread.group?.name,
      previewText = thread.preview?.let { if (it.length > ThreadSummary.PREVIEW_LIMIT) it.substring(0, ThreadSummary.PREVIEW_LIMIT) else it },
    )
  }

  companion object {
    private const val SECTION_COUNT = 6
    private val UNCHANGED_DELTAS = Array<SectionDelta>(SECTION_COUNT) { SectionDelta.Unchanged }
    private val REBUILT_DELTAS = Array<SectionDelta>(SECTION_COUNT) { SectionDelta.Rebuilt }

    internal val ROW_ORDER: Comparator<ThreadListRow> = Comparator { a, b ->
      val c = a.sortKey.compareTo(b.sortKey)
      if (c != 0) c else a.ref.environmentId.value.compareTo(b.ref.environmentId.value)
    }

    private fun RowStatus.ticks(): Boolean = this == RowStatus.Working || this == RowStatus.Preparing || this == RowStatus.Waiting

    private fun isApproval(kind: RequestKind?): Boolean =
      kind == RequestKind.Command || kind == RequestKind.FileRead || kind == RequestKind.FileChange || kind == RequestKind.McpElicitation || kind == RequestKind.Permission

    fun isListed(thread: ThreadSummary): Boolean =
      thread.archivedAt.epochMs == Timestamp.ABSENT && thread.deletedAt.epochMs == Timestamp.ABSENT && thread.lineage.listed

    fun status(thread: ThreadSummary, nowMs: Long): RowStatus = status(thread, nowMs, childSignal = false)

    internal fun status(thread: ThreadSummary, nowMs: Long, childSignal: Boolean): RowStatus {
      val kind = thread.pendingRequest?.kind
      if (isApproval(kind)) return RowStatus.Approval
      if (kind == RequestKind.UserInput) return RowStatus.Input
      if (thread.backgroundTaskNeedsUser) return RowStatus.NeedsYou
      if (thread.pendingGuestMessageCount > 0) return RowStatus.Request
      val run = thread.status
      if (run == RunStatus.Running && thread.blockedOnThreadWait) return RowStatus.Waiting
      if (run == RunStatus.Preparing) return RowStatus.Preparing
      if (run == RunStatus.Queued || run == RunStatus.Starting || run == RunStatus.Running || run == RunStatus.Waiting) return RowStatus.Working
      if (thread.backgroundTaskCount > 0) return RowStatus.Waiting
      if (run == RunStatus.Failed) {
        if (thread.lastErrorClass == "usage_limit") return RowStatus.Limited
        if (unseenFailure(thread)) return RowStatus.Failed
      }
      if (woke(thread, nowMs, childSignal)) return RowStatus.Woke
      if (unseenCompletion(thread)) return RowStatus.Done
      return RowStatus.Idle
    }

    private fun isLiveRun(thread: ThreadSummary): Boolean =
      thread.status == RunStatus.Queued || thread.status == RunStatus.Starting || thread.status == RunStatus.Running || thread.status == RunStatus.Preparing

    private fun isSettled(thread: ThreadSummary): Boolean =
      when (thread.settledOverride) {
        SettledOverride.Settled -> true
        SettledOverride.Active -> false
        else -> thread.settledAt.msOrNull() != null
      }

    private fun pendingQuestionAt(thread: ThreadSummary): Long? {
      val reqAt = if (thread.pendingRequest?.kind == RequestKind.UserInput) thread.pendingRequest.createdAt.msOrNull() else null
      val bgAt = if (thread.backgroundTaskNeedsUser) thread.backgroundTaskNeedsUserAt.msOrNull() else null
      return when {
        reqAt == null -> bgAt
        bgAt == null -> reqAt
        else -> maxOf(reqAt, bgAt)
      }
    }

    private fun failureEdgeAt(thread: ThreadSummary): Long? {
      if (thread.status != RunStatus.Failed) return null
      if (thread.latestRunId != null) {
        return if (thread.latestRunCompletedAtKnown) thread.latestRunCompletedAt.msOrNull() else thread.updatedAt.msOrNull()
      }
      return thread.updatedAt.msOrNull()
    }

    internal fun raisedHand(thread: ThreadSummary, childSignal: Boolean): Boolean {
      val request = thread.pendingRequest
      if (request != null && request.kind != RequestKind.UserInput) return true
      val hasQuestion = request?.kind == RequestKind.UserInput || thread.backgroundTaskNeedsUser
      val snoozedAt = thread.snoozedAt.msOrNull()
      if (hasQuestion) {
        val questionAt = pendingQuestionAt(thread)
        if (snoozedAt == null || questionAt == null || questionAt > snoozedAt) return true
      }
      if (childSignal) return true
      if (thread.pendingGuestMessageCount > 0) return true
      if (thread.status == RunStatus.Failed) {
        val failedAt = failureEdgeAt(thread)
        if (snoozedAt == null || (failedAt != null && failedAt > snoozedAt)) return true
      }
      return false
    }

    private fun wokeAt(thread: ThreadSummary, nowMs: Long, childSignal: Boolean): Long? {
      val wakeAt = thread.snoozedUntil.msOrNull() ?: return null
      if (raisedHand(thread, childSignal)) {
        val snoozedAt = thread.snoozedAt.msOrNull()
        val failedAt = if (thread.status == RunStatus.Failed) failureEdgeAt(thread) else null
        val questionAt = pendingQuestionAt(thread)
        val freshFailure = failedAt != null && (snoozedAt == null || failedAt > snoozedAt)
        val freshQuestion = questionAt != null && snoozedAt != null && questionAt > snoozedAt
        if (freshFailure && (!freshQuestion || failedAt >= questionAt)) return failedAt
        if (freshQuestion) return questionAt
        return thread.updatedAt.msOrNull() ?: snoozedAt
      }
      return if (wakeAt <= nowMs) wakeAt else null
    }

    private fun woke(thread: ThreadSummary, nowMs: Long, childSignal: Boolean): Boolean {
      if (isSettled(thread)) return false
      val wakeAt = wokeAt(thread, nowMs, childSignal) ?: return false
      val visited = thread.lastVisitedAt.msOrNull()
      if (visited != null && visited >= wakeAt) return false
      val completed =
        if (thread.latestRunCompletedAtKnown) thread.latestRunCompletedAt.msOrNull()
        else if (thread.status == RunStatus.Idle || thread.status.isTerminal) thread.updatedAt.msOrNull()
        else null
      if (completed != null && completed >= wakeAt) return false
      return true
    }

    fun unseenCompletion(thread: ThreadSummary): Boolean {
      if (thread.latestRunId == null) return false
      val run = thread.status
      val completed =
        when {
          thread.latestRunCompletedAtKnown -> thread.latestRunCompletedAt
          run == RunStatus.Idle || run.isTerminal -> thread.updatedAt
          else -> Timestamp.None
        }
      val completedAt = completed.msOrNull() ?: return false
      if (run == RunStatus.Interrupted || run == RunStatus.Cancelled) return false
      if (thread.latestRunQuiet) return false
      val visit = thread.lastVisitedAt
      if (visit.epochMs == Timestamp.ABSENT) return false
      val visited = visit.msOrNull() ?: return true
      return completedAt > visited
    }

    private fun unseenFailure(thread: ThreadSummary): Boolean {
      val visit = thread.lastVisitedAt
      if (visit.epochMs == Timestamp.ABSENT) return true
      val failedAt =
        thread.latestRunCompletedAt.msOrNull() ?: thread.latestRunStartedAt.msOrNull() ?: thread.latestRunRequestedAt.msOrNull() ?: return true
      val visited = visit.msOrNull() ?: return true
      return failedAt > visited
    }

    private fun statusSince(thread: ThreadSummary, status: RowStatus): Long? =
      when (status) {
        RowStatus.Working, RowStatus.Preparing ->
          thread.activityRunStartedAt.msOrNull() ?: thread.latestRunStartedAt.msOrNull() ?: thread.latestRunRequestedAt.msOrNull()
        RowStatus.Waiting -> thread.latestRunCompletedAt.msOrNull() ?: thread.latestRunStartedAt.msOrNull()
        RowStatus.Approval, RowStatus.Input -> thread.pendingRequest?.createdAt?.msOrNull()
        else -> null
      }

    private fun prefixedSortKey(prefix: Char, value: Long, id: String): String {
      val chars = CharArray(21 + id.length)
      chars[0] = prefix
      write19(chars, 1, value)
      chars[20] = '\u0000'
      for (i in id.indices) chars[21 + i] = id[i]
      return chars.concatToString()
    }

    private fun sortKey(value: Long, id: String): String {
      val chars = CharArray(20 + id.length)
      write19(chars, 0, value)
      chars[19] = '\u0000'
      for (i in id.indices) chars[20 + i] = id[i]
      return chars.concatToString()
    }

    private fun write19(out: CharArray, offset: Int, value: Long) {
      var n = value.coerceAtLeast(0)
      for (i in offset + 18 downTo offset) {
        out[i] = ('0'.code + (n % 10).toInt()).toChar()
        n /= 10
      }
    }

    private fun ascending(epochMs: Long): String = epochMs.coerceAtLeast(0).toString().padStart(19, '0')
  }
}
