package dev.deepu.fast.app.dock

import dev.deepu.fast.app.design.FastGeometry
import dev.deepu.fast.app.nav.RootTab
import dev.deepu.fast.app.palette.TabDestination
import dev.deepu.fast.app.palette.TabLayout
import dev.deepu.fast.app.theme.Glyph
import dev.deepu.fast.app.theme.Glyphs
import dev.deepu.fast.app.ui.NavTab

internal val DockHeight = FastGeometry.dockHeight

internal fun dockDestinations(layout: TabLayout, tab: RootTab): List<TabDestination> {
  val destinations = layout.visible.filterTo(mutableListOf()) { it != TabDestination.Inbox && it != TabDestination.Settings }
  val active = TabDestination.entries.first { it.id == tab.key }
  if (active != TabDestination.Settings && active != TabDestination.Inbox && active !in destinations) destinations.add(active)
  val capacity = TabLayout.Capacity - if (TabDestination.Inbox in layout.visible) 2 else 1
  while (destinations.size > capacity) {
    destinations.removeAt(destinations.indexOfLast { !it.required && it != active })
  }
  return destinations + TabDestination.Settings
}

internal val FilledInbox = Glyph("M2 13l3 -9h14l3 9v5a2 2 0 0 1 -2 2h-16a2 2 0 0 1 -2 -2z M5 12h4l2 3h2l2 -3h4l-2 -6h-10z", true)
private val gear = Glyph("M9 2h6l.6 3.1 2.7 1.6 3-.8 2 4.9-2.6 2v2.5l1.2 2.7-4.1 3.3-2.6-1.6-2.4.6-.9 2.2H8l-.6-3-2.4-1.7-2.2.3-1.8-5 2.2-1.8.6-2.6L2.7 6l4.1-2.5 1.6 1z M12 8a4 4 0 1 0 0 8a4 4 0 1 0 0 -8", true)
private val chat = Glyph("M6 3h12a4 4 0 0 1 4 4v7a4 4 0 0 1 -4 4h-5l-6 4v-4h-1a4 4 0 0 1 -4 -4v-7a4 4 0 0 1 4 -4z M7 8h10v1.5h-10z M7 12h6.5v1.5h-6.5z", true)
private val pulls = Glyph("M4 8a3 3 0 1 1 3 0v8a3 3 0 1 1 -3 0z M10 6l5 -5v3.5h2a3 3 0 0 1 3 3v8.5a3 3 0 1 1 -3 0v-8.5h-2v3.5z", true)
private val usage = Glyph(
  "M4 8.4h2.15q.65 0 .65 .65v7.8q0 .65 -.65 .65H4q-.65 0 -.65 -.65v-7.8q0 -.65 .65 -.65z " +
    "M8.6 4.45h2.15q.65 0 .65 .65v11.75q0 .65 -.65 .65H8.6q-.65 0 -.65 -.65V5.1q0 -.65 .65 -.65z " +
    "M13.2 6.45h2.15q.65 0 .65 .65v9.75q0 .65 -.65 .65H13.2q-.65 0 -.65 -.65V7.1q0 -.65 .65 -.65z " +
    "M17.8 10.35h2.15q.65 0 .65 .65v5.85q0 .65 -.65 .65H17.8q-.65 0 -.65 -.65V11q0 -.65 .65 -.65z " +
    "M3.3 18.95h17.4a.85 .85 0 0 1 0 1.7H3.3a.85 .85 0 0 1 0 -1.7z", true,
)
private val issue = Glyph("M2 12a10 10 0 1 0 20 0a10 10 0 1 0 -20 0 M11 6h2v8h-2z M11 16h2v2h-2z", true)
private val clock = Glyph("M2 12a10 10 0 1 0 20 0a10 10 0 1 0 -20 0 M11 6h2v5l4 3l-1 2l-5 -4z", true)

internal fun TabDestination.navTab(select: (RootTab) -> Unit, settings: () -> Unit): NavTab = when (this) {
  TabDestination.Chats -> NavTab("Chats", Glyphs.Message, selectedGlyph = chat) { select(RootTab.Chats) }
  TabDestination.Pulls -> NavTab("PRs", Glyphs.PullRequest, selectedGlyph = pulls) { select(RootTab.Pulls) }
  TabDestination.Usage -> NavTab("Usage", Glyphs.Usage, selectedGlyph = usage) { select(RootTab.Usage) }
  TabDestination.Issues -> NavTab("Issues", Glyphs.AlertCircle, selectedGlyph = issue) { select(RootTab.Issues) }
  TabDestination.Schedules -> NavTab("Schedules", Glyphs.Clock, selectedGlyph = clock) { select(RootTab.Schedules) }
  TabDestination.Settings -> NavTab("Settings", Glyphs.Settings, selectedGlyph = gear, onClick = settings)
  TabDestination.Inbox -> error("Inbox is a separate control")
}
