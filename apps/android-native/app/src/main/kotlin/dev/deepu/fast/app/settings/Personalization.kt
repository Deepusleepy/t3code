package dev.deepu.fast.app.settings

import android.content.Context
import dev.deepu.fast.app.palette.TabDestination
import dev.deepu.fast.app.palette.TabLayout
import dev.deepu.fast.app.theme.DevicePrefs
import dev.deepu.fast.app.theme.defaultOn
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred

internal enum class ChatOption(val group: String, val label: String, val detail: String) {
  Actions("Messages", "Show message actions", "You can always tap or hold a message for its actions. Swipe right to see timestamps."),
  LastMessage("Opening threads", "Open threads at your last message", "Show your last message at the top with the reply below it, instead of jumping to the end."),
  Resize("Attachments", "Resize image attachments", "Scale attached images to at most 2000px on the longest edge. Turn off to keep original dimensions up to 10 MB. Some providers reject oversized images in long threads."),
  Haptics("Feedback", "Streaming haptics", "Vibrate while replies stream in."),
}

internal enum class RowField(val label: String) {
  ProjectIcon("Project icon"), Title("Thread title"), Time("Time and status"), Environment("Environment"),
  Spacer("Spacer"), Pull("Pull request"), Agent("Provider"), Project("Project name"), Branch("Branch and worktree"),
  Subagents("Running subagents"), Issues("Linked issues"),
}

internal val defaultLines = listOf(
  listOf(RowField.ProjectIcon, RowField.Title, RowField.Time), emptyList(),
  listOf(RowField.Environment, RowField.Spacer, RowField.Pull, RowField.Agent), RowField.entries.drop(7),
)

internal val editableTabs = listOf(TabDestination.Chats, TabDestination.Pulls, TabDestination.Usage, TabDestination.Issues)

internal data class NavigationOrder(
  val order: List<TabDestination> = editableTabs,
  val hidden: Set<TabDestination> = emptySet(),
) {
  val shown = order.filterNot { it in hidden }.take(3)
  val preview = shown + TabDestination.Settings

  fun toggle(tab: TabDestination) = copy(hidden = if (tab in hidden) hidden - tab else hidden + tab)

  fun move(index: Int, by: Int) = copy(order = order.toMutableList().apply { add(index + by, removeAt(index)) })

  companion object {
    fun from(layout: TabLayout) = NavigationOrder(
      layout.order.filter { it in editableTabs },
      if (layout == TabLayout.Default) emptySet() else layout.hidden.intersect(editableTabs.toSet()),
    )
  }
}

internal data class Personalization(
  val chat: Set<ChatOption> = setOf(ChatOption.Resize),
  val tabs: NavigationOrder? = null,
  val lines: List<List<RowField>> = defaultLines,
  val sameHeight: Boolean = true,
  val multiple: Boolean = true,
  val fullSwipe: String = "Settle",
  val secondSwipe: String = "Snooze",
)

internal class PersonalizationPrefs(context: Context, scope: CoroutineScope, firstFrame: Deferred<Unit>?) :
  DevicePrefs<Personalization>(context, "personalization", Personalization(), scope, firstFrame,
    read = { saved ->
      val order = (saved["tabs"] as? String)?.split(',')?.mapNotNull { id -> editableTabs.find { it.id == id } }
      val hidden = (saved["hiddenTabs"] as? Set<*>) ?: emptySet<String>()
      val lines = (saved["lines"] as? String)?.split(';')?.map { line ->
        line.split(',').mapNotNull { name -> RowField.entries.find { it.name == name } }
      }
      Personalization(
        chat = ChatOption.entries.filterTo(mutableSetOf()) {
          if (it == ChatOption.Resize) saved.defaultOn(it.name) else saved[it.name] == true
        },
        tabs = order?.takeIf { it.size == editableTabs.size && it.containsAll(editableTabs) }?.let {
          NavigationOrder(it, it.filterTo(mutableSetOf()) { tab -> tab.id in hidden })
        },
        lines = lines?.takeIf { it.size == 4 && it.flatten().size == RowField.entries.size && it.flatten().containsAll(RowField.entries) } ?: defaultLines,
        sameHeight = saved.defaultOn("sameHeight"),
        multiple = saved.defaultOn("multiple"),
        fullSwipe = saved["fullSwipe"] as? String ?: "Settle",
        secondSwipe = saved["secondSwipe"] as? String ?: "Snooze",
      )
    },
    write = { value ->
      ChatOption.entries.forEach { putBoolean(it.name, it in value.chat) }
      value.tabs?.let { tabs ->
        putString("tabs", tabs.order.joinToString(",") { it.id })
        putStringSet("hiddenTabs", tabs.hidden.mapTo(mutableSetOf()) { it.id })
      }
      putString("lines", value.lines.joinToString(";") { line -> line.joinToString(",") { it.name } })
      putBoolean("sameHeight", value.sameHeight)
      putBoolean("multiple", value.multiple)
      putString("fullSwipe", value.fullSwipe)
      putString("secondSwipe", value.secondSwipe)
    },
  )
