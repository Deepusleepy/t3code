package dev.deepu.fast.core.present

import dev.deepu.fast.core.EnvironmentId
import dev.deepu.fast.core.ProjectId
import dev.deepu.fast.core.ThreadId
import dev.deepu.fast.core.domain.Project
import dev.deepu.fast.core.domain.RawJson
import dev.deepu.fast.core.domain.ThreadGroup
import dev.deepu.fast.core.domain.Timestamp
import dev.deepu.fast.core.newthread.checkout
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertSame
import kotlin.test.assertTrue

class HomeOrganizationTest {
  private fun checkout(host: String, key: String) =
    ProjectCheckout(ProjectRef(EnvironmentId(host), ProjectId("p")), "App", 100, key, relativeFolder = "")

  private val mac = checkout("mac", "org/app")
  private val msi = checkout("msi", "org/app")
  private val cloud = checkout("cloud", "other/app")
  private val projects = listOf(mac, msi, cloud)
  private val release = ThreadGroup("release", "Release").namedGroup()!!

  private fun row(project: ProjectCheckout, id: String, section: ThreadListSection = ThreadListSection.Active, at: Long = 10) =
    ThreadListPresenter(project.ref.environmentId, null).unsentOnly(ThreadId(id)).copy(
      projectId = project.ref.projectId,
      projectTitle = project.title,
      updatedAtEpochMs = at,
      section = section,
      status = if (section == ThreadListSection.Working) RowStatus.Working else RowStatus.Idle,
      pinned = section == ThreadListSection.Pinned,
      onHost = section != ThreadListSection.Unsent,
    )

  private fun list(vararg rows: ThreadListRow) = ThreadListModel(
    1,
    ThreadListSection.entries.map { section -> rows.filter { it.section == section } },
    SettledShelf(rows.count { it.section == ThreadListSection.Settled }, false, false),
    rows.filter { it.attention != null }.sortedWith(attentionOrder),
  )

  private fun HomeOrganization.group(section: HomeSection) = section(section).single() as ThreadGroupBlock

  private fun HomeOrganization.folder() = section(HomeSection.Active).single() as ProjectFolderBlock

  @Test
  fun sharedScopeFiltersAcrossMachinesWithoutMergingNamesakesOrEqualThreadIds() {
    val done = row(mac, "same", at = 80).copy(attention = Attention.Result(null, Timestamp(80), false))
    val ask = row(msi, "same", at = 90)
    val waiting = ask.copy(attention = Attention.Waiting(listOf(WaitingSignal(ask.ref, null, Timestamp(90)))))
    val other = row(cloud, "same", at = 70)
    val options = HomeOptions(selectedProjectKey = "org/app")
    val home = HomeOrganization(list(done, waiting, other), projects, options = options)
    assertEquals(listOf("org/app", "other/app"), home.picker.map { it.key })
    assertEquals(90L, home.picker.first().latestActivityMs)
    assertEquals(setOf(mac.ref, msi.ref), home.selectedScope?.members)
    assertEquals(listOf(ThreadBlock(done), ThreadBlock(waiting)), home.section(HomeSection.Active))
    assertEquals(listOf(waiting), home.visibleList.waiting)
    assertFalse(home.includes(other))
    assertEquals(3, home.next(options = HomeOptions(mode = ProjectGroupingMode.Separate)).picker.size)
    val single = home.next(options = options.copy(environmentId = msi.ref.environmentId))
    assertEquals(setOf(msi.ref), single.selectedScope?.members)
    assertFalse(single.includes(done))
  }

  @Test
  fun savedFolderSurvivesComputerFiltersAndLateSnapshots() {
    val upper = mac.copy(relativeFolder = "Packages/API")
    val api = msi.copy(relativeFolder = "Packages/API", windows = true)
    val web = api.copy(ref = api.ref.copy(projectId = ProjectId("web")), relativeFolder = "packages/web")
    val apiRows = List(7) { row(api, it.toString()) }
    val webRow = row(web, "web")
    val options = HomeOptions(mode = ProjectGroupingMode.RepositoryPath, foldersMode = true)
    val projects = listOf(upper, api, web)
    val all = HomeOrganization(list(*apiRows.toTypedArray(), webRow), projects, options = options)
    val saved = all.picker.single { api.ref in it.members }.key
    val collapsed = options.copy(selectedProjectKey = saved, collapsedFolderKeys = setOf(saved))
    val selected = all.next(options = collapsed)
    for (home in listOf(
      selected.next(options = collapsed.copy(environmentId = api.ref.environmentId)),
      selected.next(options = collapsed.copy(disabledEnvironmentIds = setOf("mac"))),
    )) {
      assertEquals(setOf(api.ref), home.selectedScope?.members)
      assertTrue(home.includes(apiRows.first()))
      assertFalse(home.includes(webRow))
      assertTrue(home.folder().collapsed)
    }

    val windows = all.next(projects = listOf(api.copy(relativeFolder = "packages/api"), web))
    val restored = windows.next(options = collapsed)
    assertEquals(setOf(api.ref), restored.selectedScope?.members)
    assertTrue(restored.folder().collapsed)
    val first = windows.picker.single { api.ref in it.members }.key
    val showingAll = options.copy(selectedProjectKey = first, showAllFolderKeys = setOf(first))
    val expanded = windows.next(options = showingAll)
    val loaded = expanded.next(projects = projects)
    assertEquals(setOf(upper.ref, api.ref), loaded.selectedScope?.members)
    assertFalse(loaded.includes(webRow))
    assertEquals(apiRows, loaded.folder().rows)
    assertTrue(loaded.folder().canShowLess)
    val less = loaded.toggleFolderShowAll(loaded.folder().scope.key)
    val preview = loaded.next(options = showingAll.copy(showAllFolderKeys = less))
    assertEquals(6, preview.folder().rows.size)
    assertFalse(preview.folder().canShowLess)
    assertEquals(setOf(saved), preview.toggleFolderShowAll(preview.folder().scope.key))

    val closed = showingAll.copy(showAllFolderKeys = emptySet(), collapsedFolderKeys = setOf(first))
    val folded = windows.next(options = closed).next(projects = projects)
    assertTrue(folded.folder().collapsed)
    val open = folded.toggleFolderCollapse(folded.folder().scope.key)
    val reopened = folded.next(options = closed.copy(collapsedFolderKeys = open))
    assertEquals(6, reopened.folder().rows.size)
    assertFalse(reopened.folder().collapsed)
    assertEquals(setOf(saved), reopened.toggleFolderCollapse(reopened.folder().scope.key))

    val lower = cloud.copy(canonicalKey = upper.canonicalKey, relativeFolder = "packages/api")
    val siblings = selected.next(projects = projects + lower)
    assertEquals(setOf(upper.ref, api.ref), siblings.selectedScope?.members)
    assertTrue(apiRows.all(siblings::includes))
    assertFalse(siblings.includes(row(lower, "cloud")))
    assertTrue(siblings.folder().collapsed)
    val narrowed = siblings.next(options = collapsed.copy(environmentId = api.ref.environmentId))
    assertEquals(setOf(api.ref), narrowed.selectedScope?.members)
    assertFalse(narrowed.includes(webRow))
    val cloudOnly = siblings.next(options = collapsed.copy(environmentId = lower.ref.environmentId))
    assertEquals(null, cloudOnly.selectedScope)
  }

  @Test
  fun togglesRemoveAllAliasesButPreserveCaseSensitiveSiblingsAndOtherFolders() {
    val upper = mac.copy(relativeFolder = "Packages/API")
    val lower = cloud.copy(canonicalKey = upper.canonicalKey, relativeFolder = "packages/api")
    val mode = ProjectGroupingMode.RepositoryPath
    val upperKey = upper.scopeKey(mode)
    val lowerKey = lower.scopeKey(mode)
    val web = "org/app::packages/web"
    val keys = setOf(upperKey, lowerKey, web)
    val options = HomeOptions(mode = mode, foldersMode = true, collapsedFolderKeys = keys, showAllFolderKeys = keys)
    val aliases = HomeOrganization(list(row(upper, "api")), listOf(upper), options = options)
    assertEquals(setOf(web), aliases.toggleFolderCollapse(upperKey))
    assertEquals(setOf(web), aliases.toggleFolderShowAll(upperKey))
    val distinct = aliases.next(projects = listOf(upper, lower))
    assertEquals(setOf(lowerKey, web), distinct.toggleFolderCollapse(upperKey))
    assertEquals(setOf(upperKey, web), distinct.toggleFolderShowAll(lowerKey))
  }

  @Test
  fun scratchArchivedAndPhysicalFallbacksKeepPickerOrderStable() {
    val scratch = listOf(mac, cloud).map { it.copy(isScratch = true) }
    val physical = msi.copy(canonicalKey = null)
    val grouped = logicalProjectScopes(scratch + physical, emptyList(), ProjectGroupingMode.Separate)
    assertEquals(2, grouped.size)
    assertEquals(setOf(mac.ref, cloud.ref), grouped.single { it.title == "No project" }.members)
    assertEquals(2, logicalProjectScopes(listOf(mac.copy(canonicalKey = null), physical), emptyList()).size)
    val nested = mac.copy(relativeFolder = "api")
    val archived = cloud.copy(archived = true)
    val input = listOf(nested, msi, archived)
    val home = HomeOrganization(list(row(mac, "a"), row(cloud, "b", at = 400)), input, options = HomeOptions(selectedProjectKey = "other/app"))
    assertEquals(msi, home.picker.single().representative)
    assertEquals(null, home.selectedScope)
    assertEquals(100L, home.scopes.single { !it.hasNonArchived }.latestActivityMs)
    assertEquals(logicalProjectScopes(input, emptyList()), logicalProjectScopes(input.reversed(), emptyList()))
    val tied = logicalProjectScopes(projects, emptyList())
    assertEquals(listOf("org/app", "other/app"), tied.map { it.key })
  }

  @Test
  fun repositoryFilterKeepsRowsAndActivityFromEarlierRegistrations() {
    val host = mac.ref.environmentId
    val project = Project(ProjectId("old"), "Old", "/work/app", null, Timestamp(1), Timestamp.None)
    val old = project.checkout(host)
    val current = project.copy(id = ProjectId("new"), workspaceRoot = "/work/app/", updatedAt = Timestamp(2),
      repositoryIdentity = RawJson("""{"canonicalKey":"org/app"}""")).checkout(host)
    val earlier = row(old, "earlier", at = 55)
    val home = HomeOrganization(list(earlier, row(current, "later")), listOf(old, current), options = HomeOptions(selectedProjectKey = "org/app"))
    assertTrue(home.includes(earlier))
    assertEquals(55L, home.picker.single().latestActivityMs)
    assertEquals(current, home.picker.single().representative)
  }

  @Test
  fun archivedPinKeepsAnOpenClonesEmptyFolderUntilThePinHostIsDisabled() {
    val pin = mac.copy(archived = true, pinned = true)
    val options = HomeOptions(foldersMode = true)
    val home = HomeOrganization(list(), listOf(pin, msi, cloud), options = options)
    assertEquals(msi, home.folder().scope.representative)
    assertTrue(home.picker.first().pinned)
    val archived = home.next(projects = listOf(pin))
    assertTrue(archived.picker.isEmpty())
    assertTrue(archived.section(HomeSection.Active).isEmpty())
    val disabled = home.next(options = options.copy(disabledEnvironmentIds = setOf("mac")))
    assertTrue(disabled.section(HomeSection.Active).isEmpty())
    assertFalse(disabled.picker.any { it.pinned })
    assertEquals(80L, home.next(list = list(row(pin, "old", at = 80), row(msi, "new"))).folder().scope.latestActivityMs)
  }

  @Test
  fun humanSendTimesKeepAgentUpdatesOutOfThePreviewAndPickerOrder() {
    val recent = List(5) { row(mac, "recent$it", at = 40 + it.toLong()) }
    val agent = row(mac, "agent", at = 100)
    val human = row(mac, "human", at = 20)
    val other = row(cloud, "other", at = 60)
    val options = HomeOptions(foldersMode = true, folderSendTimes = mapOf(agent.ref to 10L, human.ref to 30L))
    val home = HomeOrganization(list(*recent.toTypedArray(), agent, human, other), projects, options = options)
    val folder = home.section(HomeSection.Active).filterIsInstance<ProjectFolderBlock>().single { mac.ref in it.scope.members }
    assertEquals(recent.reversed() + human, folder.rows)
    assertEquals(cloud, home.picker.first().representative)
    assertEquals(44L, folder.scope.latestActivityMs)
    val legacy = home.next(options = options.copy(folderSendTimes = mapOf(agent.ref to Timestamp.ABSENT)))
    assertEquals(agent, (legacy.section(HomeSection.Active).first() as ProjectFolderBlock).rows.first())
  }

  @Test
  fun waitingPinKeepsItsCompanionPinnedWhileTheRequestAppearsOnlyOnce() {
    val pin = row(mac, "pin", ThreadListSection.Pinned)
    val ask = pin.copy(attention = Attention.Waiting(listOf(WaitingSignal(pin.ref, null, Timestamp(90)))))
    val running = row(msi, "running", ThreadListSection.Working)
    val home = HomeOrganization(list(ask, running), projects, mapOf(pin.ref to release, running.ref to release))
    assertEquals(listOf(ask, running), home.group(HomeSection.Pinned).members)
    assertEquals(listOf(home.group(HomeSection.Pinned)), HomeSection.entries.flatMap(home::section))
    assertEquals(listOf(ask), home.visibleList.waiting)
  }

  @Test
  fun outboxWithoutProjectStaysVisibleOnlyOnEligibleHosts() {
    val unknown = ThreadListPresenter(msi.ref.environmentId, null).unsentOnly(ThreadId("offline"))
    val options = HomeOptions(selectedProjectKey = mac.canonicalKey)
    val home = HomeOrganization(list(unknown, row(cloud, "other", ThreadListSection.Unsent)), projects, options = options)
    assertEquals(listOf(ThreadBlock(unknown)), home.section(HomeSection.NotConfirmed))
    assertFalse(home.next(options = options.copy(disabledEnvironmentIds = setOf("msi"))).includes(unknown))
    assertFalse(home.next(options = options.copy(environmentId = mac.ref.environmentId)).includes(unknown))
  }

  @Test
  fun pinCollectsRunningCompanionsButLeavesParkedMembersAndTheirTogglesIndependent() {
    val pin = row(mac, "a", ThreadListSection.Pinned)
    val running = row(msi, "b", ThreadListSection.Working)
    val snoozed = row(cloud, "c", ThreadListSection.Snoozed)
    val settled = row(msi, "d", ThreadListSection.Settled)
    val rows = listOf(pin, running, snoozed, settled)
    val groups = rows.associate { it.ref to release } + (running.ref to release.copy(icon = "rocket", color = "blue"))
    val home = HomeOrganization(list(*rows.toTypedArray()), projects, groups)
    val pinned = home.group(HomeSection.Pinned)
    assertEquals(listOf(pin, running), pinned.members)
    assertEquals(setOf(mac.ref.environmentId, msi.ref.environmentId), pinned.memberEnvironments)
    assertFalse(pinned.collapsed)
    assertEquals("rocket", pinned.icon)
    assertEquals("blue", home.group(HomeSection.Snoozed).color)
    assertTrue(home.section(HomeSection.Working).isEmpty())
    assertTrue(home.group(HomeSection.Snoozed).collapsed)
    assertTrue(home.group(HomeSection.Settled).collapsed)
    assertTrue(home.group(HomeSection.Snoozed).visibleMembers.isEmpty())
    val selected = home.next(options = HomeOptions(selectedThread = snoozed.ref))
    assertEquals(listOf(snoozed), selected.group(HomeSection.Snoozed).visibleMembers)
    val toggled = emptySet<String>().toggleGroup(pinned.collapseKey).toggleGroup(home.group(HomeSection.Snoozed).collapseKey)
    val flipped = home.next(options = HomeOptions(toggledGroupKeys = toggled))
    assertTrue(flipped.group(HomeSection.Pinned).collapsed)
    assertFalse(flipped.group(HomeSection.Snoozed).collapsed)
    assertTrue(flipped.group(HomeSection.Settled).collapsed)
    val unpinned = flipped.next(list = list(pin.copy(section = ThreadListSection.Active, pinned = false), running, snoozed, settled))
    assertTrue(unpinned.group(HomeSection.Active).collapsed)
    assertEquals(2, unpinned.group(HomeSection.Active).members.size)
    assertEquals(pinned, home.next(options = HomeOptions(foldersMode = true)).group(HomeSection.Pinned))
  }

  @Test
  fun activeGroupsLeadWhileSettledGroupsKeepTheirFirstPosition() {
    val rows = List(5) { row(mac, it.toString()) }
    val groups = mapOf(rows[1].ref to release, rows[3].ref to release.copy(groupId = "second"), rows[4].ref to release)
    val home = HomeOrganization(list(*rows.toTypedArray()), projects, groups)
    val active = home.section(HomeSection.Active)
    assertEquals(listOf(rows[1], rows[4]), (active.first() as ThreadGroupBlock).members)
    assertEquals(listOf(rows[3]), (active[1] as ThreadGroupBlock).members)
    assertEquals(listOf(ThreadBlock(rows[0]), ThreadBlock(rows[2])), active.drop(2))
    val parked = home.next(list = list(*rows.map { it.copy(section = ThreadListSection.Settled) }.toTypedArray()))
    assertEquals(listOf("0", "release", "2", "second"), parked.section(HomeSection.Settled).map {
      if (it is ThreadBlock) it.row.ref.threadId.value else (it as ThreadGroupBlock).groupId
    })
  }

  @Test
  fun disableRemovesPinsAndOutboxFromViewAndReenableRestoresExactly() {
    val pin = row(msi, "a", ThreadListSection.Pinned)
    val draft = row(msi, "b", ThreadListSection.Unsent)
    val live = row(mac, "a", ThreadListSection.Working)
    val groups = mapOf(pin.ref to release, live.ref to release)
    val input = list(pin, draft, live)
    val home = HomeOrganization(input, projects, groups)
    val disabled = home.next(options = HomeOptions(disabledEnvironmentIds = setOf("msi")))
    assertTrue(disabled.section(HomeSection.Pinned).isEmpty())
    assertTrue(disabled.section(HomeSection.NotConfirmed).isEmpty())
    assertEquals(listOf(live), disabled.group(HomeSection.Active).members)
    assertTrue(disabled.picker.none { msi.ref in it.members })
    val restored = disabled.next(options = HomeOptions())
    assertEquals(listOf(ThreadBlock(draft)), restored.section(HomeSection.NotConfirmed))
    assertEquals(listOf(pin, live), restored.group(HomeSection.Pinned).members)
    assertSame(draft, input.rowOf(draft.ref))
  }

  @Test
  fun foldersPreviewExpandCollapseAndKeepOnlySelectedOrPinnedEmptyScopes() {
    val rows = List(8) { row(if (it % 2 == 0) mac else msi, it.toString()) }
    val working = row(mac, "w", ThreadListSection.Working)
    val options = HomeOptions(foldersMode = true)
    val home = HomeOrganization(list(*rows.toTypedArray(), working), projects, rows.associate { it.ref to release }, options)
    val preview = home.folder()
    assertEquals(rows.take(6), preview.rows)
    assertEquals(3, preview.hiddenCount)
    assertTrue(preview.hasHiddenActivity)
    assertTrue(home.section(HomeSection.Working).isEmpty())
    val sent = home.next(options = options.copy(folderSendTimes = mapOf(working.ref to 50L, rows.last().ref to 40L))).folder()
    assertEquals(listOf(working, rows.last()) + rows.take(4), sent.rows)
    assertFalse(sent.hasHiddenActivity)
    val expanded = options.copy(showAllFolderKeys = setOf(preview.scope.key))
    val all = home.next(options = expanded).folder()
    assertEquals(rows + working, all.rows)
    assertEquals(0, all.hiddenCount)
    assertTrue(all.canShowLess)
    assertFalse(all.hasHiddenActivity)
    val collapsed = home.next(options = expanded.copy(collapsedFolderKeys = expanded.showAllFolderKeys, selectedThread = working.ref)).folder()
    assertEquals(listOf(working), collapsed.rows)
    assertTrue(collapsed.collapsed)
    assertEquals(8, collapsed.hiddenCount)
    assertFalse(collapsed.hasHiddenActivity)
    assertTrue(home.next(options = options.copy(selectedProjectKey = cloud.canonicalKey)).folder().rows.isEmpty())
    val pinned = home.next(list = list(), projects = listOf(mac, cloud.copy(pinned = true))).folder()
    assertEquals(cloud.copy(pinned = true), pinned.scope.representative)
    assertTrue(pinned.rows.isEmpty())
  }

  @Test
  fun largeThreeHostListReusesUnchangedLayoutAndPreservesEveryRowOnce() {
    val rows = List(510) { row(projects[it % 3], (it / 3).toString()) }
    val groups = rows.filterIndexed { i, _ -> i % 4 != 0 }.mapIndexed { i, row -> row.ref to release.copy(groupId = "g" + i % 31) }.toMap()
    val model = list(*rows.toTypedArray())
    val home = HomeOrganization(model, projects, groups)
    val blocks = home.section(HomeSection.Active)
    assertEquals(blocks.size, blocks.map { it.key }.toSet().size)
    val members = blocks.flatMap { if (it is ThreadBlock) listOf(it.row) else (it as ThreadGroupBlock).members }
    assertEquals(rows.size, members.size)
    assertEquals(rows.toSet(), members.toSet())
    assertSame(home, home.next(model, projects, groups))
  }

  @Test
  fun twoClonesOnOneHostStayDistinctAfterRestoringTheGroupingAndChangingComputers() {
    val left = mac.copy(workspacePath = "/one/app", relativeFolder = "src")
    val right = left.copy(ref = left.ref.copy(projectId = ProjectId("second")), workspacePath = "/two/app")
    val old = right.copy(ref = right.ref.copy(projectId = ProjectId("prior")), updatedAtMs = 50)
    val web = right.copy(ref = right.ref.copy(projectId = ProjectId("web")), workspacePath = "/two/web", relativeFolder = "web")
    val clones = listOf(left, right, old, web, msi)
    val input = list(row(left, "one"), row(right, "two"), row(old, "old"), row(web, "web"))
    val home = HomeOrganization(input, clones)
    assertEquals(1, home.picker.size)
    val saved = setOf("unrelated").withGroupingMode(ProjectGroupingMode.RepositoryPath)
    assertEquals(3, home.next(options = HomeOptions(collapsedFolderKeys = saved)).picker.size)
    val separate = saved.withGroupingMode(ProjectGroupingMode.Separate)
    val options = HomeOptions(collapsedFolderKeys = separate, selectedProjectKey = right.scopeKey(ProjectGroupingMode.Separate))
    val restored = home.next(options = options)
    assertEquals(4, restored.picker.size)
    assertEquals(setOf(right.ref, old.ref), restored.selectedScope?.members)
    assertEquals(listOf("two", "old"), input.rows.filter(restored::includes).map { it.ref.threadId.value })
    val single = restored.next(options = options.copy(environmentId = mac.ref.environmentId))
    assertEquals(restored.selectedScope, single.selectedScope)
    val away = single.next(options = options.copy(environmentId = msi.ref.environmentId))
    assertEquals(null, away.selectedScope)
    assertEquals(restored.selectedScope, away.next(options = options).selectedScope)
    assertEquals(setOf("unrelated"), separate.withGroupingMode(ProjectGroupingMode.Repository))
  }

  @Test
  fun disabledHostIsAbsentFromInboxBadgesHomeSearchAndUnloadedCounts() {
    fun ask(project: ProjectCheckout): ThreadListRow {
      val row = row(project, "same")
      return row.copy(attention = Attention.Waiting(listOf(WaitingSignal(row.ref, null, Timestamp(1)))))
    }
    val shown = ask(mac)
    val hidden = ask(msi)
    val result = row(msi, "result").copy(attention = Attention.Result(null, Timestamp(5), false))
    val older = row(msi, "older", ThreadListSection.Settled)
    val counts = mapOf(mac.ref.environmentId to mapOf("p" to 2), msi.ref.environmentId to mapOf("p" to 7))
    val rows = listOf(shown, hidden, result)
    val model = ThreadListModel(45, ThreadListSection.entries.map { section -> rows.filter { it.section == section } },
      SettledShelf(10, false, false, counts, listOf(older)), rows.sortedWith(attentionOrder))
    val home = HomeOrganization(model, projects, options = HomeOptions(disabledEnvironmentIds = setOf("msi")))
    val inbox = home.visibleList
    assertEquals(listOf(shown), inbox.attention)
    assertEquals(listOf(shown), inbox.waiting)
    assertEquals(1, inbox.badge)
    assertEquals(listOf(ThreadBlock(shown)), home.section(HomeSection.Active))
    assertEquals(listOf(shown), inbox.searchableRows)
    assertEquals(2, inbox.shelf.total)
    assertEquals(0, inbox.shelf.remaining(msi.ref.environmentId, null))
    assertFalse(home.includes(msi.ref.environmentId))
    assertSame(model, home.next(options = HomeOptions()).visibleList)
    assertEquals(2, model.badge)
  }

  @Test
  fun observedMoveChainSurvivesAnArchivedOrDeletedDestinationAndStaleMiddleCopy() {
    val source = row(mac, "same")
    val middle = row(msi, "same").copy(movedFrom = source.ref)
    val last = row(cloud, "same").copy(movedFrom = middle.ref)
    val home = HomeOrganization(list(source, middle, last), projects)
    assertEquals(listOf(last), home.visibleList.rows)
    val offline = home.next(list = list(source, middle.copy(movedFrom = null)))
    assertEquals(listOf(middle.copy(movedFrom = null)), offline.visibleList.rows)
    assertEquals(listOf(source), offline.next(list = list(source)).visibleList.rows)
    val gone = offline.next(options = HomeOptions(moves = ThreadMoves(removed = setOf(last.ref))))
    assertTrue(gone.visibleList.searchableRows.isEmpty())
    assertTrue(gone.section(HomeSection.Active).isEmpty())
    assertFalse(gone.visibility.includes(source.ref))
    val scoped = gone.next(options = HomeOptions(selectedProjectKey = "org/app", moves = ThreadMoves(removed = setOf(last.ref))))
    assertEquals(listOf(middle.copy(movedFrom = null)), scoped.visibleList.rows)
    val disabled = gone.next(options = HomeOptions(disabledEnvironmentIds = setOf("cloud")))
    assertEquals(listOf(middle.copy(movedFrom = null)), disabled.visibleList.rows)
    assertEquals(listOf(last), gone.next(list = list(source, middle, last)).visibleList.rows)
  }

  @Test
  fun reusedThreadIdsDoNotInheritObservedMoves() {
    val source = row(mac, "a").copy(createdAtEpochMs = 10)
    val destination = row(msi, "b").copy(createdAtEpochMs = 20, movedFrom = source.ref)
    val home = HomeOrganization(list(source, destination), projects)
    assertEquals(listOf(destination), home.visibleList.rows)
    val missing = home.next(list = list(source))
    val replacement = destination.copy(createdAtEpochMs = 30, movedFrom = null)
    val updated = missing.next(list = list(source, replacement))
    assertEquals(listOf(source, replacement), updated.visibleList.rows)
    val last = row(cloud, "c").copy(movedFrom = replacement.ref)
    assertEquals(listOf(source, last), updated.next(list = list(source, replacement, last)).visibleList.rows)
    val newSource = source.copy(createdAtEpochMs = 40)
    assertEquals(listOf(newSource, destination), home.next(list = list(newSource, destination)).visibleList.rows)
  }

  @Test
  fun reusedSourceWithItsOwnMoveStaysVisible() {
    val source = row(mac, "a").copy(createdAtEpochMs = 10)
    val destination = row(msi, "b").copy(movedFrom = source.ref)
    val other = row(cloud, "c")
    val options = HomeOptions(moves = ThreadMoves(mapOf(source.ref to destination.ref)))
    val home = HomeOrganization(list(source, destination), projects, options = options)
    assertEquals(listOf(destination), home.visibleList.rows)
    val replacement = source.copy(createdAtEpochMs = 30, movedFrom = other.ref)
    val updated = home.next(list = list(replacement, destination, other))
    assertEquals(listOf(replacement, destination), updated.visibleList.rows)
    val refreshed = updated.next(list = list(replacement, destination, other))
    assertEquals(listOf(replacement, destination), refreshed.visibleList.rows)
  }

  @Test
  fun sourceSurvivesComputerAndCheckoutFiltersThatExcludeTheDestination() {
    val other = mac.copy(ref = mac.ref.copy(projectId = ProjectId("clone")))
    val source = row(mac, "source")
    val away = row(msi, "away").copy(movedFrom = source.ref)
    val local = row(other, "local").copy(movedFrom = source.ref)
    val home = HomeOrganization(list(source, away), projects + other)
    assertEquals(listOf(away), home.visibleList.rows)
    assertSame(home.visibleList, home.next(options = HomeOptions(foldersMode = true)).visibleList)
    val computer = HomeOptions(environmentId = mac.ref.environmentId)
    assertEquals(listOf(ThreadBlock(source)), home.next(options = computer).section(HomeSection.Active))
    val checkout = computer.copy(mode = ProjectGroupingMode.Separate, selectedProjectKey = mac.scopeKey(ProjectGroupingMode.Separate))
    val filtered = home.next(list = list(source, local), options = checkout)
    assertTrue(filtered.includes(source))
    assertFalse(filtered.includes(local))
    assertEquals(listOf(ThreadBlock(local)), filtered.next(options = computer).section(HomeSection.Active))
    val removed = ThreadMoves(mapOf(source.ref to away.ref), setOf(away.ref))
    assertTrue(home.next(list = list(source), options = computer.copy(moves = removed)).includes(source))
  }

  @Test
  fun newlySuppliedDepartureExtendsPreviouslyObservedMovesEvenWithAMissingMiddle() {
    val source = row(mac, "a")
    val middle = row(msi, "b").copy(movedFrom = source.ref)
    val last = row(cloud, "c")
    val home = HomeOrganization(list(source, middle), projects)
    val options = HomeOptions(moves = ThreadMoves(mapOf(middle.ref to last.ref)))
    val moved = home.next(list = list(source, last), options = options)
    assertEquals(listOf(last), moved.visibleList.rows)
    assertEquals(listOf(source), moved.next(list = list(source)).visibleList.rows)
  }

  @Test
  fun cyclesKeepTheSameReachableCopyRegardlessOfOrderAndIgnoreSelfMoves() {
    val a = row(mac, "a")
    val b = row(msi, "b").copy(movedFrom = a.ref)
    val c = row(cloud, "c").copy(movedFrom = b.ref)
    val self = row(mac, "self")
    val loop = listOf(a.copy(movedFrom = c.ref), b, c, self.copy(movedFrom = self.ref))
    for (rows in listOf(loop, loop.reversed())) {
      val home = HomeOrganization(list(*rows.toTypedArray()), projects)
      assertEquals(setOf(c.ref, self.ref), home.visibleList.rows.map { it.ref }.toSet())
      assertEquals(listOf(b), home.next(list = list(b)).visibleList.rows)
    }
    val links = mapOf(a.ref to b.ref, b.ref to a.ref, self.ref to self.ref)
    val home = HomeOrganization(list(b, a, self), projects, options = HomeOptions(moves = ThreadMoves(links)))
    assertEquals(listOf(a, self), home.visibleList.rows)
  }

  @Test
  fun departedLinksBridgeOlderHostsOnlyWhenTheDestinationIsKnown() {
    val a = row(mac, "a")
    val b = row(msi, "b").copy(movedFrom = a.ref)
    val c = row(cloud, "c")
    val d = row(checkout("other", "repo"), "d")
    val links = mapOf(b.ref to c.ref, c.ref to d.ref)
    val input = list(a, b, c)
    val offline = HomeOrganization(input, projects, options = HomeOptions(moves = ThreadMoves(links)))
    assertEquals(listOf(c), offline.visibleList.rows)
    val removed = HomeOptions(moves = ThreadMoves(links, setOf(d.ref)))
    assertTrue(offline.next(options = removed).visibleList.rows.isEmpty())
    assertEquals(listOf(c), offline.next(options = removed.copy(disabledEnvironmentIds = setOf("other"))).visibleList.rows)
  }

  @Test
  fun workingGraceDoesNotRestartOrDelayAnActionFailureOrStaleCompletion() {
    val work = row(mac, "run", ThreadListSection.Working)
    val done = work.copy(section = ThreadListSection.Active, status = RowStatus.Done, completedAtEpochMs = 99000)
    val home = HomeOrganization(list(work), projects)
    val grace = home.next(list = list(done), nowMs = 100000)
    assertEquals(102000L, grace.nextReturnAtMs)
    assertEquals(listOf(ThreadBlock(done)), grace.section(HomeSection.Working))
    val refreshed = grace.next(list = list(done.copy(title = "renamed")), nowMs = 101500)
    assertEquals(102000L, refreshed.nextReturnAtMs)
    assertEquals(1, refreshed.next(nowMs = 102000).section(HomeSection.Active).size)
    assertEquals(null, grace.next(list = list(work), nowMs = 101000).nextReturnAtMs)
    for (row in listOf(done.copy(failed = true), done.copy(completedAtEpochMs = 40000), done.copy(activeOrderKey = "m"),
      done.copy(section = ThreadListSection.Pinned), done.copy(attention = Attention.Waiting(listOf(WaitingSignal(done.ref, null, Timestamp(5))))))) {
      assertEquals(null, home.next(list = list(row), nowMs = 100000).nextReturnAtMs)
    }
  }

  @Test
  fun keylessGroupPinsStayAtTheirOldestMembersPlaceAfterOrderedPins() {
    val ordered = row(mac, "ordered", ThreadListSection.Pinned).copy(pinOrderKey = "z")
    val first = row(mac, "first", ThreadListSection.Pinned).copy(createdAtEpochMs = 10)
    val last = row(msi, "last", ThreadListSection.Pinned).copy(createdAtEpochMs = 50)
    val single = row(cloud, "single", ThreadListSection.Pinned).copy(createdAtEpochMs = 30)
    val home = HomeOrganization(list(ordered, last, single, first), projects, mapOf(first.ref to release, last.ref to release))
    val blocks = home.section(HomeSection.Pinned)
    assertEquals(listOf(ThreadBlock(ordered), ThreadBlock(single)), blocks.take(2))
    assertEquals(listOf(first, last), (blocks.last() as ThreadGroupBlock).members)
  }

  @Test
  fun backgroundReturnUsesTheObservedTimeAndNeverTheGraceDeadline() {
    val work = row(mac, "run", ThreadListSection.Working).copy(completedAtEpochMs = 10)
    val finished = work.copy(section = ThreadListSection.Active, status = RowStatus.Idle)
    val older = row(msi, "older").copy(returnedAtEpochMs = 90000)
    val later = row(cloud, "later").copy(returnedAtEpochMs = 101000)
    val before = HomeOrganization(list(older, work), projects)
    val pending = before.next(list = list(older, finished), nowMs = 100000)
    val after = pending.next(list = list(later, older, finished), nowMs = 102000)
    assertEquals(listOf(later, finished, older).map(::ThreadBlock), after.section(HomeSection.Active))
    assertEquals(null, after.nextReturnAtMs)
    val first = older.copy(activeOrderKey = "a")
    val second = later.copy(activeOrderKey = "b")
    val ordered = pending.next(list = list(second, finished, first), nowMs = 102000)
    assertEquals(listOf(first, second, finished).map(::ThreadBlock), ordered.section(HomeSection.Active))
    assertEquals(null, pending.next(list = list(finished.copy(activeOrderKey = "m")), nowMs = 100001).nextReturnAtMs)
  }
}
