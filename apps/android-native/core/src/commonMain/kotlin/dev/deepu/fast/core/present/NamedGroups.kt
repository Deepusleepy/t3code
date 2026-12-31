package dev.deepu.fast.core.present

import dev.deepu.fast.core.EnvironmentId
import dev.deepu.fast.core.ThreadRef
import dev.deepu.fast.core.domain.ThreadGroup

data class NamedGroup(val groupId: String, val name: String, val icon: String? = null, val color: String? = null)

fun ThreadGroup.namedGroup(): NamedGroup? =
  if (id.isNullOrBlank() || name.isNullOrBlank()) null else NamedGroup(id, name)

data class ThreadGroupBlock(
  val section: HomeSection,
  val groupId: String,
  val name: String,
  val icon: String?,
  val color: String?,
  val members: List<ThreadListRow>,
  val collapsed: Boolean,
  val memberEnvironments: Set<EnvironmentId>,
  val selectedMember: ThreadListRow?,
) : HomeBlock {
  override val key = "group:$section:$groupId"
  val collapseKey = groupCollapseKey(section, groupId)
  val visibleMembers = if (collapsed) listOfNotNull(selectedMember) else members
}

private fun HomeSection.parked() = this == HomeSection.Snoozed || this == HomeSection.Settled

fun groupCollapseKey(section: HomeSection, groupId: String) =
  if (section.parked()) section.name.lowercase() + ":" + groupId else groupId

fun Set<String>.toggleGroup(key: String): Set<String> =
  if (key in this) this - key else if (size < 200) this + key else drop(size - 199).toMutableSet().apply { add(key) }

internal class NamedGroups(
  private val byThread: Map<ThreadRef, NamedGroup>,
  private val options: HomeOptions,
) {
  private val icons = HashMap<String, NamedGroup>()
  private val pins = HashSet<String>()

  fun register(row: ThreadListRow) {
    val group = byThread[row.ref] ?: return
    if (group.icon != null && group.groupId !in icons) icons[group.groupId] = group
    if (row.section == ThreadListSection.Pinned) pins.add(group.groupId)
  }

  fun destination(row: ThreadListRow): HomeSection {
    val id = byThread[row.ref]?.groupId
    return when {
      id in pins -> HomeSection.Pinned
      row.section == ThreadListSection.Working && id == null && !options.foldersMode -> HomeSection.Working
      else -> HomeSection.Active
    }
  }

  fun blocks(section: HomeSection, rows: List<ThreadListRow>): List<HomeBlock> {
    if (rows.isEmpty()) return emptyList()
    val ordered = if (section == HomeSection.Pinned && pins.isNotEmpty()) orderPins(rows) else rows
    val grouped = linkedMapOf<String, MutableList<ThreadListRow>>()
    for (row in ordered) {
      val group = byThread[row.ref] ?: continue
      grouped.getOrPut(group.groupId) { ArrayList() }.add(row)
    }
    if (grouped.isEmpty()) return rows.map(::ThreadBlock)
    val groupsFirst = section == HomeSection.Active || section == HomeSection.Snoozed
    return buildList {
      if (groupsFirst) for (members in grouped.values) add(block(section, members))
      for (row in ordered) {
        val group = byThread[row.ref]
        if (group == null) add(ThreadBlock(row))
        else if (!groupsFirst) grouped.remove(group.groupId)?.let { add(block(section, it)) }
      }
    }
  }

  private fun orderPins(rows: List<ThreadListRow>): List<ThreadListRow> {
    val oldest = mutableMapOf<String, Long>()
    for (row in rows) {
      val id = byThread[row.ref]?.groupId ?: continue
      if (row.section == ThreadListSection.Pinned && row.pinOrderKey == null) {
        oldest[id] = minOf(oldest[id] ?: Long.MAX_VALUE, row.createdAtEpochMs)
      }
    }
    if (oldest.isEmpty()) return rows
    return rows.sortedWith(
      compareBy<ThreadListRow> { it.section != ThreadListSection.Pinned }
        .thenBy { it.pinOrderKey == null }
        .thenBy { it.pinOrderKey }
        .thenByDescending { if (it.pinOrderKey == null) oldest[byThread[it.ref]?.groupId] ?: it.createdAtEpochMs else 0L }
        .thenBy { if (it.pinOrderKey == null) it.createdAtEpochMs else 0L }
        .thenBy { it.ref.threadId.value }
        .thenBy { it.ref.environmentId.value },
    )
  }

  private fun block(section: HomeSection, members: List<ThreadListRow>): ThreadGroupBlock {
    val group = byThread.getValue(members.first().ref)
    val style = icons[group.groupId] ?: group
    val flipped = groupCollapseKey(section, group.groupId) in options.toggledGroupKeys
    return ThreadGroupBlock(
      section, group.groupId, group.name, style.icon, style.color, members,
      collapsed = section.parked() != flipped,
      memberEnvironments = members.mapTo(linkedSetOf()) { it.ref.environmentId },
      selectedMember = options.selectedThread?.let { selected -> members.firstOrNull { it.ref == selected } },
    )
  }
}
