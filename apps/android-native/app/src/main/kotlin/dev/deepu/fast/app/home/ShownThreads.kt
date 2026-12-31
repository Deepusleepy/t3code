package dev.deepu.fast.app.home

import androidx.compose.runtime.Composable
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import dev.deepu.fast.core.EnvironmentId
import dev.deepu.fast.core.ThreadRef
import dev.deepu.fast.core.domain.ShellState
import dev.deepu.fast.core.domain.Timestamp
import dev.deepu.fast.core.newthread.checkout
import dev.deepu.fast.core.present.HomeOptions
import dev.deepu.fast.core.present.HomeOrganization
import dev.deepu.fast.core.present.NamedGroup
import dev.deepu.fast.core.present.ProjectCheckout
import dev.deepu.fast.core.present.ThreadListModel
import dev.deepu.fast.core.present.ThreadListRow
import dev.deepu.fast.core.present.namedGroup
import dev.deepu.fast.core.runtime.EnvironmentModel
import dev.deepu.fast.core.runtime.LinkStatus
import dev.deepu.fast.core.runtime.T3Core
import kotlinx.coroutines.flow.StateFlow

/** A row that keeps the list still. */
fun interface RowHolder {
  /** The screen is out of sight, so whatever the row was doing is over. */
  fun letGo()
}

/** The list on screen. It stands still while any row is held, by a finger or while it closes, and then takes everything that came meanwhile at once. */
@Stable
class ShownThreads(private val live: StateFlow<ThreadListModel>) {
  var model by mutableStateOf(live.value)
    private set

  private var layout: HomeOrganization? = null
  private var holding by mutableStateOf(false)

  internal fun organize(catalog: HomeCatalog, options: HomeOptions): HomeOrganization {
    val previous = layout
    if (holding && previous != null) return previous
    return (previous?.next(model, catalog.projects, catalog.groups, options)
      ?: HomeOrganization(model, catalog.projects, catalog.groups, options)).also { layout = it }
  }

  private val holders = HashSet<RowHolder>()
  private val whenFree = ArrayList<() -> Unit>()

  suspend fun follow(): Nothing =
    try {
      live.collect { if (holders.isEmpty()) model = it }
    } finally {
      holders.toList().forEach(RowHolder::letGo)
    }

  fun catchUp() {
    if (holders.isEmpty()) model = live.value
  }

  /** False when the list stands still and [row] changed behind it. */
  fun isCurrent(row: ThreadListRow): Boolean = holders.isEmpty() || live.value.rowOf(row.ref) == row

  fun hold(holder: RowHolder) {
    holders += holder
    holding = true
  }

  /** [reset] runs together with the new list, so a closed row never opens again in the old one. */
  fun release(holder: RowHolder, reset: () -> Unit) {
    if (!holders.remove(holder)) return reset()
    whenFree += reset
    if (holders.isNotEmpty()) return
    holding = false
    model = live.value
    whenFree.forEach { it() }
    whenFree.clear()
  }
}

internal data class HomeCatalog(
  val projects: List<ProjectCheckout>,
  val groups: Map<ThreadRef, NamedGroup>,
  val drivers: Map<EnvironmentId, Map<String, String>>,
  val ready: Boolean = true,
  val folderSendTimes: Map<ThreadRef, Long> = emptyMap(),
)

internal fun ShellState.checkouts(host: EnvironmentId, scratchRoot: String?) = buildList {
  projects.forEach { add(it.checkout(host, scratchRoot)) }
}

@Composable
internal fun rememberCatalog(core: T3Core, hosts: List<EnvironmentModel>, visible: List<EnvironmentModel>, shown: Boolean): HomeCatalog {
  val facts = core.facts.valueWhile(shown)
  val checkouts = ArrayList<List<ProjectCheckout>>(hosts.size)
  val memberships = ArrayList<Map<ThreadRef, NamedGroup>>(hosts.size)
  val sends = ArrayList<Map<ThreadRef, Long>>(hosts.size)
  var ready = true
  for (host in hosts) {
    key(host.id) {
      val state = core.shell(host.id)?.valueWhile(shown)?.state
      if (state == null && host in visible && (host.link == LinkStatus.Connecting || host.link == LinkStatus.Online)) ready = false
      val shell = state ?: ShellState.Empty
      val root = facts[host.id]?.scratchRoot
      val projects = remember(shell.projects, root) { shell.checkouts(host.id, root) }
      val (groups, times) = remember(shell.threads) {
        val times = mutableMapOf<ThreadRef, Long>()
        val groups = buildMap {
          shell.threads.forEach { summary ->
            val at = summary.latestUserAuthoredMessageAt
            if (at != null && at.epochMs != Timestamp.MALFORMED) {
              times[ThreadRef(host.id, summary.id)] = at.orElse(summary.createdAt).epochMs
            }
            summary.group?.namedGroup()?.let { put(ThreadRef(host.id, summary.id), it) }
          }
        }
        groups to times
      }
      sends.add(times)
      checkouts.add(projects)
      memberships.add(groups)
    }
  }
  val drivers = remember(facts) { facts.mapValues { (_, host) -> host.providers.associate { it.instanceId to it.driver } } }
  val projects = remember(checkouts) { checkouts.flatten() }
  val groups = remember(memberships) { buildMap { memberships.forEach { putAll(it) } } }
  val times = remember(sends) { sends.singleOrNull() ?: buildMap { sends.forEach { putAll(it) } } }
  return remember(projects, groups, drivers, ready, times) { HomeCatalog(projects, groups, drivers, ready, times) }
}
