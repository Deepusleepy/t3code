package dev.deepu.fast.core.present

import dev.deepu.fast.core.EnvironmentId
import dev.deepu.fast.core.ThreadRef
import dev.deepu.fast.core.domain.ThreadSummary

private const val PREVIEW_SIZE = 6

val ThreadSummary.folderSendTimeMs: Long
  get() = maxOf(createdAt.epochMs, latestUserMessageAt.orElse(latestRunRequestedAt).epochMs)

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
)

class HomeOrganization(
  private val list: ThreadListModel,
  private val projects: List<ProjectCheckout>,
  private val groups: Map<ThreadRef, NamedGroup> = emptyMap(),
  private val options: HomeOptions = HomeOptions(),
) {
  val scopes = logicalProjectScopes(projects, list.rows, options.mode, options.disabledEnvironmentIds, options.environmentId)
  val picker = scopes.filter { it.pinned } + scopes.filter { it.hasNonArchived && !it.pinned }
  val selectedScope = picker.firstOrNull { it.key == options.selectedProjectKey }
  private val index = ProjectIndex<LogicalProjectScope>()
  private val sections: List<List<HomeBlock>>

  init {
    for (scope in scopes) for (ref in scope.members) index[ref] = scope
    val named = NamedGroups(groups, options)
    val buckets = List(HomeSection.entries.size) { ArrayList<ThreadListRow>() }
    for (row in list.waiting) if (includes(row)) buckets[HomeSection.NeedsYou.ordinal].add(row)
    for (row in list.rows) {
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
      buckets[section.ordinal].add(row)
    }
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

  fun includes(row: ThreadListRow): Boolean {
    val host = row.ref.environmentId
    return host.value !in options.disabledEnvironmentIds && (options.environmentId == null || options.environmentId == host) &&
      (selectedScope == null || index[row] === selectedScope)
  }

  fun next(
    list: ThreadListModel = this.list,
    projects: List<ProjectCheckout> = this.projects,
    groups: Map<ThreadRef, NamedGroup> = this.groups,
    options: HomeOptions = this.options,
  ): HomeOrganization =
    if (list === this.list && projects === this.projects && groups === this.groups && options == this.options) this
    else HomeOrganization(list, projects, groups, options)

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
        val members = buckets[scope.key] ?: ArrayList()
        if (members.isEmpty() && scope !== selectedScope && !scope.pinned) continue
        add(folder(scope, members))
      }
      addAll(missing)
    }
  }

  private fun sendTime(row: ThreadListRow) = options.folderSendTimes[row.ref] ?: row.updatedAtEpochMs

  private fun folder(scope: LogicalProjectScope, members: MutableList<ThreadListRow>): ProjectFolderBlock {
    val collapsed = scope.key in options.collapsedFolderKeys
    val limit = if (collapsed) 0 else PREVIEW_SIZE
    val showAll = !collapsed && scope.key in options.showAllFolderKeys
    val selected = options.selectedThread
    if (!collapsed) {
      val newest = compareByDescending<ThreadListRow> { sendTime(it) }.thenBy { it.ref.threadId.value }.thenBy { it.ref.environmentId.value }
      if (showAll || members.size <= limit) members.sortWith(newest)
      else for (i in 0 until limit) {
        var first = i
        for (j in i + 1 until members.size) if (newest.compare(members[j], members[first]) < 0) first = j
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
