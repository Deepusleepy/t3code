package dev.deepu.fast.core.newthread

import dev.deepu.fast.core.EnvironmentId
import dev.deepu.fast.core.ProjectId
import dev.deepu.fast.core.domain.Project
import dev.deepu.fast.core.domain.RawJson
import dev.deepu.fast.core.domain.Timestamp
import dev.deepu.fast.core.present.ProjectGroupingMode
import dev.deepu.fast.core.present.logicalProjectScopes
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertSame

class RepoMatchTest {
  private val mac = EnvironmentId("mac")
  private val msi = EnvironmentId("msi")

  private fun project(id: String, path: String, identity: String?, title: String = id) =
    Project(ProjectId(id), title, path, identity?.let(::RawJson), Timestamp(5), Timestamp.None)

  private val macIdentity = """{"canonicalKey":"local","origin":{"canonicalKey":"org/app","displayName":"App"},"rootPath":"/Users/dev/app"}"""
  private val msiIdentity = """{"canonicalKey":"org/app","rootPath":"d:/"}"""
  private val api = project("api", "/Users/dev/app/packages/api/", macIdentity).checkout(mac)
  private val web = project("web", "/Users/dev/app/packages/web", macIdentity).checkout(mac)
  private val windowsApi = project("server", "D:\\Packages\\API\\", msiIdentity).checkout(msi)
  private val windowsWeb = project("client", "D:/packages/web", msiIdentity).checkout(msi)

  @Test
  fun sameFolderBeatsRepositoryAndTitleInBothDirections() {
    val namesake = project("wrong", "C:\\api", """{"canonicalKey":"else/api"}""", "api").checkout(msi)
    val candidates = listOf(namesake, windowsWeb, windowsApi, web, api)
    assertSame(windowsApi, matchDraftProject(api, msi, candidates))
    assertSame(api, matchDraftProject(windowsApi, mac, candidates))
    assertSame(windowsWeb, matchDraftProject(web, msi, candidates))
    assertSame(windowsWeb, matchDraftProject(api, msi, listOf(namesake, windowsWeb)))
    val scopes = logicalProjectScopes(candidates.drop(1), emptyList(), ProjectGroupingMode.RepositoryPath)
    assertEquals(setOf("org/app::packages/api", "org/app::packages/web"), scopes.map { it.key }.toSet())
    assertEquals(setOf(api.ref, windowsApi.ref), scopes.single { it.key.endsWith("api") }.members)
    assertEquals("App", logicalProjectScopes(listOf(web, api, windowsApi), emptyList()).single().title)
  }

  @Test
  fun prefersExactSpellingAndPreservesPosixCase() {
    val exact = project("exact", "E:/packages/api", """{"canonicalKey":"org/app","rootPath":"e:/"}""").checkout(msi)
    assertSame(exact, matchDraftProject(api, msi, listOf(windowsApi, exact)))
    val otherCase = windowsApi.copy(windows = false)
    assertSame(windowsWeb, matchDraftProject(api, msi, listOf(windowsWeb, otherCase)))
    assertEquals("org/app::Packages/API", otherCase.scopeKey(ProjectGroupingMode.RepositoryPath))
  }

  @Test
  fun duplicateRegistrationsKeepAllAliasesButOnlyTheFreshestDestination() {
    val old = project("a", "d:/packages/api", null).checkout(msi)
    val clone = project("clone", "D:/other", null).checkout(msi)
    val registrations = listOf(old, windowsApi, clone)
    for (mode in ProjectGroupingMode.entries) {
      val scopes = logicalProjectScopes(registrations, emptyList(), mode)
      assertEquals(2, scopes.size)
      val apiScope = scopes.single { windowsApi.ref in it.members }
      assertEquals(setOf(windowsApi.ref, old.ref), apiScope.members)
      assertEquals(windowsApi, apiScope.representative)
      assertEquals(scopes, logicalProjectScopes(registrations.reversed(), emptyList(), mode))
    }
    val latest = old.copy(updatedAtMs = 10)
    val input = listOf(windowsApi, latest, clone)
    val inherited = logicalProjectScopes(input, emptyList()).single { it.key == "org/app" }
    assertEquals(latest.ref, inherited.representative.ref)
    assertEquals(latest.ref, matchDraftProject(api, msi, input)?.ref)
    assertEquals(api.ref, matchDraftProject(latest, mac, input + api)?.ref)
  }

  @Test
  fun windowsMatchesMixedCaseFoldersWithoutMergingDistinctPosixNames() {
    val upper = project("upper", "/Users/dev/app/Packages/API", macIdentity).checkout(mac)
    val mode = ProjectGroupingMode.RepositoryPath
    val mixed = logicalProjectScopes(listOf(upper, windowsApi), emptyList(), mode)
    assertEquals(setOf(upper.ref, windowsApi.ref), mixed.single().members)
    val distinct = logicalProjectScopes(listOf(api, upper, windowsApi), emptyList(), mode)
    assertEquals(2, distinct.size)
    assertEquals(mixed.single().members, distinct.single { windowsApi.ref in it.members }.members)
    val unc = project("unc", "//PC/Share/packages/API", """{"canonicalKey":"org/app","rootPath":"//pc/share"}""").checkout(msi)
    assertEquals(1, logicalProjectScopes(listOf(upper, unc), emptyList(), mode).size)
    val ambiguous = listOf(api, upper, unc)
    val tied = logicalProjectScopes(ambiguous, emptyList(), mode)
    assertEquals(tied, logicalProjectScopes(ambiguous.reversed(), emptyList(), mode))
    assertEquals(setOf(upper.ref, unc.ref), tied.single { unc.ref in it.members }.members)
  }

  @Test
  fun volumeRootsUncAndSegmentBoundaries() {
    val posix = """{"canonicalKey":"org/app","rootPath":"/"}"""
    val unc = """{"canonicalKey":"org/app","rootPath":"//server/share"}"""
    assertEquals("", project("root", "D:\\", msiIdentity).checkout(msi).relativeFolder)
    assertEquals("packages/api", project("api", "/packages/api", posix).checkout(mac).relativeFolder)
    assertEquals("packages/api", project("api", "\\\\Server\\Share\\packages\\api", unc).checkout(msi).relativeFolder)
    assertNull(project("wrong", "/Users/dev/app-copy/api", macIdentity).checkout(mac).relativeFolder)
    assertNull(project("wrong", "D:/packages/api", """{"canonicalKey":"org/app"}""").checkout(msi).relativeFolder)
    assertNull(project("invalid", "/broken", """{"canonicalKey":"app",""").checkout(mac).canonicalKey)
  }

  @Test
  fun onlyOpenEnabledMatchesAndNoArbitraryDefault() {
    val fallback = project("f", "C:/misc", null, "  API ").checkout(msi)
    assertSame(fallback, matchDraftProject(api, msi, listOf(windowsApi.copy(archived = true), fallback)))
    assertNull(matchDraftProject(api, msi, listOf(windowsApi), setOf("msi")))
    assertNull(matchDraftProject(api, msi, listOf(fallback.copy(title = "Other"), api)))
    val scratch = project("temp", "C:/TEMP/", null, "api").checkout(msi, "c:\\temp")
    assertNull(matchDraftProject(api, msi, listOf(scratch)))
    assertSame(scratch, matchDraftProject(api.copy(isScratch = true), msi, listOf(fallback, scratch)))
  }
}
