package dev.deepu.fast.app.palette

import dev.deepu.fast.app.palette.TabDestination.*
import kotlin.test.*
import org.junit.Test

class TabLayoutTest {
  @Test fun movesAcrossHiddenSlotsWithoutUnpinningRequiredTabs() {
    val initial = TabLayout.Default
    assertSame(initial, initial.move(Chats, true))
    assertSame(initial, initial.setVisible(Issues, true))
    val hidden = initial.setVisible(Inbox, false)
    val moved = hidden.move(Pulls, true)
    assertEquals(listOf(Pulls, Chats, Usage, Settings), moved.visible)
    assertEquals(listOf(Inbox, Issues, Schedules), moved.moreDestinations)
    assertEquals(initial.visible, moved.move(Pulls, false).setVisible(Inbox, true).visible)
    val minimum = TabDestination.entries.fold(initial) { layout, tab -> layout.setVisible(tab, false) }
    assertEquals(listOf(Chats, Settings), minimum.visible)
    assertEquals(TabLayout.Minimum, minimum.visible.size)
  }

  @Test fun completesOldOrdersAndSanitizesUnknownAndDuplicateIds() {
    val layout = TabLayout.restore(listOf("removed", "usage", "usage", "home"), listOf("home", "settings", "inbox", "?"))
    assertEquals(listOf(Usage, Chats, Pulls, Settings), layout.visible)
    assertEquals(TabDestination.entries.toSet(), layout.order.toSet())
    assertEquals(TabDestination.entries.size, layout.order.size)
    assertSame(TabLayout.Default, TabLayout.restore(listOf("obsolete"), emptyList()))
  }
}
