package dev.deepu.fast.app.home

import androidx.compose.runtime.Immutable
import dev.deepu.fast.core.EnvironmentId
import dev.deepu.fast.core.present.*
import dev.deepu.fast.core.search.SearchScope

@Immutable
sealed interface HomeItem {
  val key: String

  data class Divider(val label: String, val count: Int) : HomeItem {
    override val key = "divider:$label"
  }

  data class Thread(val row: ThreadListRow, val slim: Boolean, val grouped: Boolean = false) : HomeItem {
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
  preferences: RowPreferences = RowPreferences(),
): List<HomeItem> = buildList {
  val ranks = preferences.order.withIndex().associate { it.value to it.index }
  fun ordered(blocks: List<HomeBlock>) = if (ranks.isEmpty()) blocks else blocks.sortedBy { ranks[it.key] ?: Int.MAX_VALUE }
  for (section in sectionOrder) {
    if (section == HomeSection.Working && !preferences.working) continue
    val original = home.section(section)
    val combined = if (section == HomeSection.Active && !preferences.working) original + home.section(HomeSection.Working) else original
    val blocks = if (section == HomeSection.Active) {
      val (groups, rows) = combined.partition { it is ThreadGroupBlock }
      ordered(groups) + ordered(rows)
    } else ordered(combined)
    val settled = section == HomeSection.Settled
    if (blocks.isEmpty() && !(settled && remaining > 0)) continue
    val slim = settled || section == HomeSection.Snoozed
    val loaded = blocks.sumOf { it.count }
    when (section) {
      HomeSection.NotConfirmed -> add(HomeItem.Divider("Not confirmed", loaded))
      HomeSection.Pinned -> add(HomeItem.Divider("Pinned", loaded))
      HomeSection.Active -> Unit
      HomeSection.Working, HomeSection.Snoozed, HomeSection.Settled -> {
        val expanded = section.name in expandedShelves
        add(HomeItem.Shelf(section, if (settled) loaded + remaining else loaded, expanded))
        if (!expanded) continue
      }
    }
    var recent = section == HomeSection.Active && blocks.firstOrNull() !is ProjectFolderBlock
    var slots = if (settled) settledLimit else Int.MAX_VALUE
    for (block in blocks) {
      if (slots <= 0) break
      when (block) {
        is ThreadBlock -> {
          if (recent) {
            add(HomeItem.Divider("Recent", blocks.count { it is ThreadBlock }))
            recent = false
          }
          add(HomeItem.Thread(block.row, slim))
        }
        is ThreadGroupBlock -> {
          add(HomeItem.Group(block))
          for (index in 0 until minOf(slots, block.visibleMembers.size)) add(HomeItem.Thread(block.visibleMembers[index], slim, grouped = true))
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

private val sectionOrder = listOf(
  HomeSection.NotConfirmed, HomeSection.Pinned, HomeSection.Working,
  HomeSection.Active, HomeSection.Snoozed, HomeSection.Settled,
)
