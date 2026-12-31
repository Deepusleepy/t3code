package dev.deepu.fast.app.home

import androidx.compose.runtime.Immutable
import dev.deepu.fast.core.EnvironmentId
import dev.deepu.fast.core.present.*
import dev.deepu.fast.core.search.SearchScope

@Immutable
sealed interface HomeItem {
  val key: String

  data class Divider(val label: String) : HomeItem {
    override val key = "divider:$label"
  }

  data class Thread(val row: ThreadListRow, val slim: Boolean) : HomeItem {
    override val key = "thread:${row.ref.environmentId.value.length}:${row.ref.environmentId.value}/${row.ref.threadId.value}"
  }

  data class Folder(val block: ProjectFolderBlock) : HomeItem {
    override val key = block.key
  }

  data class Group(val block: ThreadGroupBlock) : HomeItem {
    override val key = block.key
  }

  data class Preview(val block: ProjectFolderBlock) : HomeItem {
    override val key = "preview:${block.key}"
  }

  data class Shelf(val section: HomeSection, val count: Int, val expanded: Boolean) : HomeItem {
    override val key = "shelf:$section"
  }

  data class ShowMore(val count: Int, val loading: Boolean, val failed: Boolean) : HomeItem {
    override val key = "more"
  }
}

const val SETTLED_FIRST_PAGE = 10
const val SETTLED_PAGE = 25

fun homeItems(list: ThreadListModel, expandedShelves: Set<String>, settledLimit: Int, scope: SearchScope = SearchScope()): List<HomeItem> {
  val checkout = scope.project?.let { ProjectCheckout(ProjectRef(checkNotNull(scope.computer), it), "", 0) }
  val options = HomeOptions(environmentId = scope.computer, selectedProjectKey = checkout?.scopeKey())
  val home = HomeOrganization(list, listOfNotNull(checkout), options = options)
  val remaining = scope.computer?.let { list.shelf.remaining(it, scope.project) }
    ?: (list.shelf.total - list.section(ThreadListSection.Settled).size).coerceAtLeast(0)
  return homeItems(list, expandedShelves, settledLimit, home, remaining)
}

internal fun SettledShelf.remaining(home: HomeOrganization, hosts: List<EnvironmentId>): Int =
  home.selectedScope?.members?.sumOf { remaining(it.environmentId, it.projectId) }
    ?: hosts.sumOf { remaining(it, null) }

private val HomeBlock.count: Int
  get() = when (this) {
    is ThreadBlock -> 1
    is ThreadGroupBlock -> members.size
    is ProjectFolderBlock -> rows.size + hiddenCount
  }

internal fun homeItems(
  list: ThreadListModel,
  expandedShelves: Set<String>,
  settledLimit: Int,
  home: HomeOrganization,
  remaining: Int,
): List<HomeItem> = buildList {
  for (section in HomeSection.entries) {
    val blocks = home.section(section)
    val settled = section == HomeSection.Settled
    if (blocks.isEmpty() && !(settled && remaining > 0)) continue
    val slim = settled || section == HomeSection.Snoozed
    val loaded = if (settled) blocks.sumOf { it.count } else 0
    when (section) {
      HomeSection.NotConfirmed -> add(HomeItem.Divider("Not confirmed"))
      HomeSection.NeedsYou -> add(HomeItem.Divider("Needs you"))
      HomeSection.Pinned -> add(HomeItem.Divider("Pinned"))
      HomeSection.Active -> if (blocks.firstOrNull() !is ProjectFolderBlock) add(HomeItem.Divider("Active"))
      HomeSection.Working, HomeSection.Snoozed, HomeSection.Settled -> {
        val expanded = section.name in expandedShelves
        add(HomeItem.Shelf(section, if (settled) loaded + remaining else blocks.sumOf { it.count }, expanded))
        if (!expanded) continue
      }
    }
    var slots = if (settled) settledLimit else Int.MAX_VALUE
    for (block in blocks) {
      if (slots <= 0) break
      when (block) {
        is ThreadBlock -> add(HomeItem.Thread(block.row, slim))
        is ThreadGroupBlock -> {
          add(HomeItem.Group(block))
          for (index in 0 until minOf(slots, block.visibleMembers.size)) add(HomeItem.Thread(block.visibleMembers[index], slim))
        }
        is ProjectFolderBlock -> {
          add(HomeItem.Folder(block))
          block.rows.mapTo(this) { HomeItem.Thread(it, slim) }
          if (!block.collapsed && (block.hiddenCount > 0 || block.canShowLess)) add(HomeItem.Preview(block))
        }
      }
      slots -= block.count
    }
    if (settled) {
      val more = loaded + remaining - minOf(loaded, settledLimit)
      val short = loaded < settledLimit
      if (more > 0) add(HomeItem.ShowMore(minOf(SETTLED_PAGE, more), short && list.shelf.loading, short && list.shelf.failed))
    }
  }
}
