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
    val nested = root.copy(id = "repo", scopeId = "lib", runId = RunId("later"), appRunOrdinal = 7, ref = "second", filesTotal = FileTotals(1, 1, 0))
    val scope = CheckpointScope("lib", "/home/lib", "Library", "/home/lib")
    val turns = ThreadCheckpoints(listOf(root, nested, nested.copy(id = "second", scopeId = "project", status = "missing"),
      root.copy(appRunOrdinal = 100, status = "stale"), root.copy(runId = null), root.copy(appRunOrdinal = null)), listOf(scope)).turns()
    assertEquals(listOf(7L, 1L), turns.map { it.number })
    assertEquals(2, turns.first().checkpoints.size)
    val patch = "diff --git a/lib b/lib\n@@ -0,0 +1 @@\n+added"
    val diff = TurnDiff(workspace.thread, 6, 7, "", listOf(RepositoryDiff("Library", "/home/lib", "../lib", patch)))
    val review = turnReview(workspace, turns.first(), diff)
    assertEquals("../lib", review.repositories.single().relative)
    assertEquals("lib", review.repositories.single().files.single().info.path)
    assertFalse(review.truncated)
    assertTrue(turnReview(workspace, turns.first(), diff.copy(repositories = emptyList())).truncated)
  }
}
