package dev.deepu.fast.app.palette

internal enum class TabDestination(val id: String, val required: Boolean = false) {
  Chats("home", true),
  Inbox("inbox"),
  Pulls("pulls"),
  Usage("usage"),
  Settings("settings", true),
  Issues("issues"),
  Schedules("schedules"),
}

@ConsistentCopyVisibility
internal data class TabLayout private constructor(val order: List<TabDestination>, val hidden: Set<TabDestination>) {
  val visible = order.filterNot { it in hidden }
  val moreDestinations = order.filter { it in hidden }

  fun arrange(tabs: List<TabDestination>, shown: List<TabDestination>): TabLayout {
    val remaining = order.filterNot { it in tabs }
    val hidden = (hidden - tabs.toSet()) + (tabs - shown.toSet()) + TabDestination.Schedules
    return TabLayout(tabs + remaining, hidden)
  }

  fun available(inboxEnabled: Boolean) =
    if (inboxEnabled) this else TabLayout(order - TabDestination.Inbox, hidden - TabDestination.Inbox)

  fun canToggle(tab: TabDestination) =
    if (tab in hidden) visible.size < Capacity else !tab.required && visible.size > Minimum

  fun setVisible(tab: TabDestination, show: Boolean, inboxEnabled: Boolean = true): TabLayout {
    val available = available(inboxEnabled)
    if (tab !in available.order || show == (tab in visible) || !available.canToggle(tab)) return this
    val next = if (show) hidden - tab else hidden + tab
    return TabLayout(order, if (show && visible.size == Capacity) next + TabDestination.Inbox else next)
  }

  fun move(tab: TabDestination, up: Boolean, inboxEnabled: Boolean = true): TabLayout {
    val visible = available(inboxEnabled).visible
    val index = visible.indexOf(tab)
    if (index < 0) return this
    val other = visible.getOrNull(if (up) index - 1 else index + 1) ?: return this
    val next = order.toMutableList()
    next[order.indexOf(tab)] = other
    next[order.indexOf(other)] = tab
    return TabLayout(next, hidden)
  }

  companion object {
    const val Capacity = 5
    const val Minimum = 2
    val Default = TabLayout(TabDestination.entries, setOf(TabDestination.Issues, TabDestination.Schedules))

    fun restore(order: List<String>, hidden: List<String>): TabLayout {
      val tabs = TabDestination.entries
      val known = order.mapNotNull { id -> tabs.find { it.id == id } }.distinct()
      if (known.isEmpty()) return Default
      val complete = known + tabs.filterNot { it in known }
      val optional = complete.filterNot { it.required }
        .filterNot { it.id in hidden || (it !in known && it in Default.hidden) }
        .take(Capacity - tabs.count { it.required })
      return TabLayout(complete, complete.filterTo(mutableSetOf()) { !it.required && it !in optional })
    }
  }
}
