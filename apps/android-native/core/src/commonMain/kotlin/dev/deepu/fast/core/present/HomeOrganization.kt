package dev.deepu.fast.core.present

import dev.deepu.fast.core.EnvironmentId
import dev.deepu.fast.core.ThreadRef
import dev.deepu.fast.core.domain.Timestamp
import kotlin.time.Clock
import kotlin.time.ExperimentalTime

private const val PREVIEW_SIZE = 6
private const val RETURN_GRACE_MS = 2_000L
private const val STALE_RETURN_MS = 60_000L
private data class WorkingReturn(val deadline: Long, val observedAt: Long?, val orderKey: String?)

private fun ThreadListRow.workingReturn(previous: ThreadListRow?, pending: WorkingReturn?, nowMs: Long): WorkingReturn? {
  if (section != ThreadListSection.Active || failed || status != RowStatus.Idle && status != RowStatus.Done) return null
  if (pending != null) return pending.takeIf { it.orderKey == activeOrderKey }
  if (previous == null || previous.activeOrderKey != activeOrderKey) return null
  val completed = completedAtEpochMs?.takeUnless { it == previous.completedAtEpochMs }
  if (completed != null && completed <= nowMs - STALE_RETURN_MS) return null
  return WorkingReturn(nowMs + RETURN_GRACE_MS, nowMs.takeIf { completed == null }, activeOrderKey)
}

@OptIn(ExperimentalTime::class)
private fun now() = Clock.System.now().toEpochMilliseconds()

internal fun ThreadListRow.folderSendTimeMs(times: Map<ThreadRef, Long>): Long =
  times[ref]?.takeIf { it > Timestamp.MALFORMED } ?: humanSendAtEpochMs ?: updatedAtEpochMs

enum class HomeSection { NotConfirmed, Pinned, NeedsYou, Active, Working, Snoozed, Settled }

sealed interface HomeBlock {
  val key: String
}

data class ThreadBlock(val row: ThreadListRow) : HomeBlock {
  override val key = "thread:${row.ref.environmentId.value.length}:${row.ref.environmentId.value}/${row.ref.threadId.value}"
}

data class ProjectFolderBlock(
  val scope: LogicalProjectScope,
  val rows: List<ThreadListRow>,
  val hiddenCount: Int,
  val hasHiddenActivity: Boolean,
  val collapsed: Boolean,
  val canShowLess: Boolean,
) : HomeBlock {
  override val key = "folder:${scope.key}"
}

data class HomeOptions(
  val mode: ProjectGroupingMode = ProjectGroupingMode.Repository,
  val disabledEnvironmentIds: Set<String> = emptySet(),
  val environmentId: EnvironmentId? = null,
  val selectedProjectKey: String? = null,
  val toggledGroupKeys: Set<String> = emptySet(),
  val foldersMode: Boolean = false,
  val collapsedFolderKeys: Set<String> = emptySet(),
  val showAllFolderKeys: Set<String> = emptySet(),
  val selectedThread: ThreadRef? = null,
  val folderSendTimes: Map<ThreadRef, Long> = emptyMap(),
  val moves: ThreadMoves = ThreadMoves(),
)

class HomeOrganization private constructor(
  private val list: ThreadListModel,
  private val projects: List<ProjectCheckout>,
  private val groups: Map<ThreadRef, NamedGroup>,
  private val options: HomeOptions,
  previous: HomeOrganization?,
  nowMs: Long,
) {
  constructor(
    list: ThreadListModel,
    projects: List<ProjectCheckout>,
    groups: Map<ThreadRef, NamedGroup> = emptyMap(),
    options: HomeOptions = HomeOptions(),
  ) : this(list, projects, groups, options, null, now())

  val mode = options.groupingMode()
  private val moves: ThreadMoves = if (list === previous?.list && options.moves == previous.options.moves) previous.moves
    else options.moves.observe(list, previous?.moves)
  val visibility: ThreadVisibility
  val visibleList: ThreadListModel
  private val returns = mutableMapOf<ThreadRef, WorkingReturn>()
  val nextReturnAtMs: Long?

  val scopes: List<LogicalProjectScope>
  val picker: List<LogicalProjectScope>
  val selectedScope: LogicalProjectScope?
  private val collapsedKeys: Map<String, List<String>>
  private val showAllKeys: Map<String, List<String>>
  private val index = ProjectIndex<LogicalProjectScope>()
  private val sections: List<List<HomeBlock>>

  init {
    val catalog = ProjectCatalog(projects, mode)
    val selectedKey = options.selectedProjectKey?.let(catalog::resolve)
    visibility = moves.visibility(list, options) {
      if (selectedKey == null) null else catalog.scopes(emptyList(), options.disabledEnvironmentIds, options.environmentId, emptyMap())
        .firstOrNull { it.key == selectedKey && it.hasNonArchived }
    }
    visibleList = if (previous != null && list === previous.list && visibility == previous.visibility) previous.visibleList else list.visible(visibility)
    scopes = catalog.scopes(visibleList.rows, options.disabledEnvironmentIds, options.environmentId, options.folderSendTimes)
    picker = buildList {
      scopes.filterTo(this) { it.hasNonArchived && it.pinned }
      scopes.filterTo(this) { it.hasNonArchived && !it.pinned }
    }
    selectedScope = picker.firstOrNull { it.key == selectedKey }
    collapsedKeys = catalog.savedKeysByFolder(options.collapsedFolderKeys)
    showAllKeys = catalog.savedKeysByFolder(options.showAllFolderKeys)
    for (scope in scopes) for (ref in scope.members) index[ref] = scope
    val named = NamedGroups(groups, options)
    val buckets = List(HomeSection.entries.size) { ArrayList<ThreadListRow>() }
    val working = previous?.visibleList?.section(ThreadListSection.Working).orEmpty()
    val previousWork = if (working.isEmpty()) emptyMap() else working.associateBy { it.ref }
    for (row in visibleList.waiting) if (includes(row)) buckets[HomeSection.NeedsYou.ordinal].add(row)
    for (row in visibleList.rows) {
      if (!includes(row)) continue
      named.register(row)
      if (row.attention is Attention.Waiting) continue
      val section = when (row.section) {
        ThreadListSection.Unsent -> HomeSection.NotConfirmed
        ThreadListSection.Pinned -> HomeSection.Pinned
        ThreadListSection.Active, ThreadListSection.Working -> named.destination(row)
        ThreadListSection.Snoozed -> HomeSection.Snoozed
        ThreadListSection.Settled -> HomeSection.Settled
      }
      if (section == HomeSection.Active && !options.foldersMode && row.ref !in groups) {
        val exit = row.workingReturn(previousWork[row.ref], previous?.returns?.get(row.ref), nowMs)
        if (exit != null) {
          if (exit.observedAt != null || exit.deadline > nowMs) returns[row.ref] = exit
          if (exit.deadline > nowMs) {
            buckets[HomeSection.Working.ordinal].add(row)
            continue
          }
        }
      }
      buckets[section.ordinal].add(row)
    }
    nextReturnAtMs = returns.values.minOfOrNull { if (it.deadline > nowMs) it.deadline else Long.MAX_VALUE }?.takeUnless { it == Long.MAX_VALUE }
    val active = buckets[HomeSection.Active.ordinal]
    if (active.any { it.activeOrderKey != null } || returns.values.any { it.observedAt != null && it.deadline <= nowMs }) active.sortWith(
      compareBy<ThreadListRow> { it.activeOrderKey == null }
        .thenBy { it.activeOrderKey }
        .thenByDescending { maxOf(it.returnedAtEpochMs, returns[it.ref]?.observedAt ?: 0L) }
        .thenBy { it.ref.threadId.value }.thenBy { it.ref.environmentId.value },
    )
    if (nextReturnAtMs != null) buckets[HomeSection.Working.ordinal].sortWith(
      compareByDescending<ThreadListRow> { it.workingSendAtEpochMs }
        .thenBy { it.ref.threadId.value }.thenBy { it.ref.environmentId.value },
    )
    sections = HomeSection.entries.map { section ->
      val rows = buckets[section.ordinal]
      when {
        section == HomeSection.Active && options.foldersMode -> folders(rows)
        section == HomeSection.NotConfirmed || section == HomeSection.NeedsYou || section == HomeSection.Working -> rows.map(::ThreadBlock)
        else -> named.blocks(section, rows)
      }
    }
  }

  fun section(section: HomeSection): List<HomeBlock> = sections[section.ordinal]

  fun toggleFolderCollapse(key: String): Set<String> =
    collapsedKeys[key]?.let { options.collapsedFolderKeys - it } ?: (options.collapsedFolderKeys + key)

  fun toggleFolderShowAll(key: String): Set<String> =
    showAllKeys[key]?.let { options.showAllFolderKeys - it } ?: (options.showAllFolderKeys + key)

  fun includes(host: EnvironmentId) = visibility.includes(host) && (options.environmentId == null || options.environmentId == host)

  fun includes(row: ThreadListRow): Boolean {
    if (!includes(row.ref.environmentId) || !visibility.includes(row.ref)) return false
    return selectedScope == null || index[row] === selectedScope || row.section == ThreadListSection.Unsent && row.projectId.value.isEmpty()
  }

  fun next(
    list: ThreadListModel = this.list,
    projects: List<ProjectCheckout> = this.projects,
    groups: Map<ThreadRef, NamedGroup> = this.groups,
    options: HomeOptions = this.options,
    nowMs: Long = now(),
  ): HomeOrganization =
    if (list === this.list && projects === this.projects && groups === this.groups && options == this.options &&
      (nextReturnAtMs ?: Long.MAX_VALUE) > nowMs) this
    else HomeOrganization(list, projects, groups, options, this, nowMs)

  private fun folders(rows: List<ThreadListRow>): List<HomeBlock> {
    val buckets = HashMap<String, MutableList<ThreadListRow>>()
    val missing = ArrayList<ThreadBlock>()
    for (row in rows) {
      val scope = index[row]
      if (scope == null) missing.add(ThreadBlock(row))
      else buckets.getOrPut(scope.key) { ArrayList() }.add(row)
    }
    return buildList {
      for (scope in picker + scopes.filterNot { it.hasNonArchived }) {
        if (selectedScope != null && scope !== selectedScope) continue
        val members = buckets[scope.key]
        if (members == null && scope !== selectedScope && !(scope.pinned && scope.hasNonArchived)) continue
        add(folder(scope, members ?: ArrayList()))
      }
      addAll(missing)
    }
  }

  private fun sendTime(row: ThreadListRow) = row.folderSendTimeMs(options.folderSendTimes)

  private fun compare(a: ThreadListRow, b: ThreadListRow, at: Long, bt: Long): Int {
    if (at != bt) return bt.compareTo(at)
    val id = a.ref.threadId.value.compareTo(b.ref.threadId.value)
    return if (id != 0) id else a.ref.environmentId.value.compareTo(b.ref.environmentId.value)
  }

  private fun folder(scope: LogicalProjectScope, members: MutableList<ThreadListRow>): ProjectFolderBlock {
    val collapsed = scope.key in collapsedKeys
    val limit = if (collapsed) 0 else PREVIEW_SIZE
    val showAll = !collapsed && scope.key in showAllKeys
    val selected = options.selectedThread
    if (!collapsed) {
      if (showAll || members.size <= limit) members.sortWith { a, b -> compare(a, b, sendTime(a), sendTime(b)) }
      else for (i in 0 until limit) {
        var first = i
        var firstTime = sendTime(members[first])
        for (j in i + 1 until members.size) {
          val time = sendTime(members[j])
          if (compare(members[j], members[first], time, firstTime) < 0) {
            first = j
            firstTime = time
          }
        }
        if (first != i) {
          val row = members[first]
          members[first] = members[i]
          members[i] = row
        }
      }
    }
    var activity = false
    var hidden = 0
    var extra: ThreadListRow? = null
    for (i in limit until members.size) {
      val row = members[i]
      if (row.ref == selected) extra = row
      else {
        hidden++
        if (row.unread || row.attention != null || row.status != RowStatus.Idle && row.status != RowStatus.Connecting) activity = true
      }
    }
    val shown = when {
      showAll || hidden == 0 -> members
      extra != null -> members.take(limit) + extra
      else -> members.take(limit)
    }
    return ProjectFolderBlock(scope, shown, if (showAll) 0 else hidden, !showAll && activity, collapsed, showAll && hidden > 0)
  }
}
