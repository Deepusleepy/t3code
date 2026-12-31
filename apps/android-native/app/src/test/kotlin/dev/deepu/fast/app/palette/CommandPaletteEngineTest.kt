package dev.deepu.fast.app.palette

import dev.deepu.fast.core.EnvironmentId
import dev.deepu.fast.core.ProjectId
import dev.deepu.fast.core.ThreadId
import dev.deepu.fast.core.ThreadRef
import dev.deepu.fast.core.present.*
import kotlin.system.measureNanoTime
import kotlin.test.*
import org.junit.Test

internal fun thread(title: String, host: String = "Studio", project: String = "Atlas") = ThreadListRow(
  ref = ThreadRef(EnvironmentId(host), ThreadId(title)),
  section = ThreadListSection.Active,
  sortKey = "",
  title = title,
  projectId = ProjectId(project),
  projectTitle = project,
  environmentLabel = host,
  providerInstanceId = null,
  providerLabel = null,
  status = RowStatus.Idle,
  statusSinceEpochMs = null,
  updatedAtEpochMs = 0,
  settledAtEpochMs = null,
  snoozedUntilEpochMs = null,
  pinned = false,
  unread = false,
  errorText = null,
  groupName = null,
  previewText = null,
)

internal fun checkout(host: String) = ProjectCheckout(
  ProjectRef(EnvironmentId(host), ProjectId("Atlas")), "Atlas", 0, canonicalKey = "org/atlas",
  workspacePath = "/work/atlas",
)

class CommandPaletteEngineTest {
  @Test fun ranksExactPrefixWordSubstringAndFuzzyMatchesAcrossSections() {
    val titles = listOf("rebuild", "Big UI library design", "Build docs", "Build", "Nightly build")
    val engine = CommandPaletteEngine(emptyList(), titles.map { thread(it) })
    assertEquals(
      listOf("Build", "Build docs", "Nightly build", "rebuild", "Big UI library design"),
      engine.search("  BuILD ").single().entries.map { it.title },
    )
    assertEquals(PaletteEntry.Command.SwitchHost, engine.search("swho").first().entries.first())
    assertEquals(PaletteEntry.Command.Pulls, engine.search("pull requests").first().entries.first())
    assertTrue(engine.search("[.*]").isEmpty())
  }

  @Test fun prefersLaterWordStartsAndMatchesWholeCodePoints() {
    val titles = listOf("rebuild", "prebuild build", "a😀🪀", "a😀🚀")
    val engine = CommandPaletteEngine(emptyList(), titles.map { thread(it) })
    assertEquals("prebuild build", engine.search("build").single().entries.first().title)
    assertEquals("a😀🚀", engine.search("a🚀").single().entries.single().title)
  }

  @Test fun keepsHostIdentityAndLogicalRepositoryMembership() {
    val rows = listOf(thread("Settings"), thread("Settings", "Remote"))
    val projects = logicalProjectScopes(listOf(checkout("Studio"), checkout("Remote")), rows)
    val engine = CommandPaletteEngine(projects, rows + rows + thread("Local").copy(onHost = false))
    val first = engine.search("settings").first().entries
    assertEquals(2, first.map { it.key }.distinct().size)
    assertEquals(rows.map { it.ref }, first.map { (it as PaletteEntry.Thread).ref })
    val scope = (engine.search("/work").first().entries.single() as PaletteEntry.Project).scope
    assertEquals(2, scope.members.size)
    assertTrue(engine.search("Remote").any { it.entries.any { entry -> entry.detail == "Remote · Atlas" } })
    assertTrue(engine.search("Local").isEmpty())
  }

  @Test fun keepsBestLateHitAndBoundsWorkOnLargeLists() {
    val rows = List(1200) { thread("Review workspace change $it") } + thread("Workspace")
    val engine = CommandPaletteEngine(emptyList(), rows)
    val matches = engine.search("workspace").first().entries
    assertEquals(8, matches.size)
    assertEquals("Workspace", matches.first().title)
    assertEquals("Review workspace change 0", matches[1].title)
    val queries = listOf("w", "work", "wksp", "change 1199", "absent")
    repeat(100) { engine.search(queries[it % queries.size]) }
    val times = LongArray(301) { measureNanoTime { engine.search(queries[it % queries.size]) } }.sorted()
    println("1201 threads: median ${times[150]} ns, p95 ${times[285]} ns")
    assertTrue(times[150] < 1_000_000, "Median search took ${times[150]} ns")
  }
}
