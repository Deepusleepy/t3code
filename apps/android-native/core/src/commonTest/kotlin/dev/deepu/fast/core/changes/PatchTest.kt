package dev.deepu.fast.core.changes

import dev.deepu.fast.core.EnvironmentId
import dev.deepu.fast.core.RunId
import dev.deepu.fast.core.ThreadId
import dev.deepu.fast.core.domain.*
import dev.deepu.fast.core.files.Workspace
import kotlin.test.*
import kotlinx.coroutines.test.runTest

class PatchTest {
  private val workspace = Workspace(EnvironmentId("home"), ThreadId("thread"), "/home/app")
  private val repo = Repository("demo", "/home/lib", "../lib", Revision("id", "main", "work", "1234", "rev"), emptyList())

  @Test
  fun quotesFollowOldAndNewNumbersAcrossReplacementsAndRejectGaps() = runTest {
    val diff = """diff --git a/old.kt b/new.kt
rename from old.kt
rename to new.kt
--- a/old.kt
+++ b/new.kt
@@ -9,3 +21,3 @@ fun example
 one
-old
+```
 three
@@ -80 +100 @@
-last
+end
\ No newline at end of file
"""
    val patch = PatchBudget().parse(diff).single()
    val hunk = patch.hunks.first()
    val old = assertNotNull(patch.quote(repo, hunk, Side.Old, 9..11, ChangeScope.Branch, "Why?"))
    assertTrue(old.contains("main · 1234 · work · rev · Old · old.kt → new.kt"))
    assertTrue(old.endsWith("`../lib/old.kt:9-11`\n```kt\none\nold\nthree\n```\n\nWhy?"))
    val new = assertNotNull(patch.quote(repo, hunk, Side.New, 21..23, ChangeScope.Branch, ""))
    assertTrue(new.endsWith("`../lib/new.kt:21-23`\n````kt\none\n```\nthree\n````"))
    assertNull(patch.quote(repo, hunk, Side.New, 21..100, ChangeScope.Branch, ""))
    assertNull(patch.quote(repo, hunk, Side.New, 21..21, ChangeScope.Branch, "x".repeat(31_999)))
  }

  @Test
  fun incompleteBinaryAndExcessivePatchesNeverSupplySelectableRows() = runTest {
    val file = "diff --git a/image b/image\n"
    for (raw in listOf("GIT binary patch", "Binary files a/image and b/image differ", "@@ -1 +1 @@\n-gone\n[truncated]", "@@ -1 +1 @@\n-x\n+" + "z".repeat(16_385),
      "@@ -0,0 +1,32001 @@\n" + "+x\n".repeat(32_001), "@@ -2 +4 @@\n-a\n+b\n+c")) {
      val patch = PatchBudget().parse(file + raw).single()
      assertTrue(patch.hunks.isEmpty())
      assertNotNull(patch.omission)
    }
    val deleted = PatchBudget().parse("diff --git a/x b/x\n--- \"a/\\303\\251.txt\"\n+++ /dev/null\n@@ -4 +0,0 @@\n-deleted\n").single()
    assertTrue(deleted.deleted)
    assertEquals("é.txt", deleted.path)
    assertNull(deleted.hunks.single().lines.single().new)
    assertTrue(deleted.quote(repo, deleted.hunks.single(), Side.Old, 4..4, ChangeScope.Uncommitted, "")!!.contains("Deleted"))
  }

  @Test
  fun turnsKeepTheirRealOrdinalsAndRepositoryOnlyPatches() = runTest {
    val root = TurnCheckpoint("root", "project", RunId("one"), 1, "ready", "first", emptyList(), null)
    val latest = root.copy(id = "latest", runId = RunId("later"), appRunOrdinal = 7, status = "missing")
    val lib = latest.copy(id = "lib7", scopeId = "lib", status = "ready", appRunOrdinal = null, ref = "lib-ref", filesTotal = FileTotals(1, 1, 0))
    val api = lib.copy(id = "api7", scopeId = "api", ref = "api-ref")
    val scopes = listOf("lib", "api").map { CheckpointScope(it, "/home/$it", it, "/home/$it") }
    val turns = ThreadCheckpoints(listOf(root, latest, lib, api, lib.copy(id = "baseline", runId = null), api.copy(id = "stale", status = "stale"),
      root.copy(appRunOrdinal = 100, status = "stale"), root.copy(runId = null), root.copy(appRunOrdinal = null)), scopes).turns()
    assertEquals(listOf(7L, 1L), turns.map { it.number })
    val patch = "diff --git a/shared.kt b/shared.kt\n@@ -0,0 +1 @@\n+added"
    val repos = listOf("lib", "api").map { RepositoryDiff(it, "/home/$it", "../$it", patch) }
    val diff = TurnDiff(workspace.thread, 6, 7, "", repos)
    val review = turnReview(workspace, turns.first(), diff)
    assertFalse(review.truncated)
    assertEquals(2, review.repositories.size)
    for (repo in review.repositories) {
      val content = assertNotNull(repo.files.single().patch)
      val quote = assertNotNull(content.quote(repo, content.hunks.single(), Side.New, 1..1, review.scope, ""))
      assertTrue(quote.startsWith("Turn 7 · ${repo.name}-ref · New"))
      assertTrue(quote.contains("../${repo.name}/shared.kt:1"))
    }
    assertTrue(turnReview(workspace, turns.first(), diff.copy(repositories = repos.take(1))).truncated)
    assertTrue(turnReview(workspace, turns.first(), diff.copy(repositories = emptyList())).truncated)
  }
}
