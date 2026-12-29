package dev.deepu.fast.core.changes

import dev.deepu.fast.core.fakehost.Reply
import dev.deepu.fast.core.net.string
import dev.deepu.fast.core.runtime.paired
import kotlin.test.*
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive

class ChangesTest {
  private fun <T> Read<T>.ready() = assertIs<Read.Ready<T>>(this).value

  @Test
  fun revalidatesContentEvenIfTheHostRepeatsCountsAndFingerprint() = runTest {
    val rig = paired()
    val ref = rig.ref(1)
    val tools = rig.core.tools(ref.environmentId)
    val changes = Changes(tools, assertNotNull(tools.workspace(ref.threadId)))
    val tag = "review.getDiffPreview"
    rig.world.diffText = rig.world.diffText.replace("+new", "+Aa")
    for (scope in listOf(ChangeScope.Uncommitted, ChangeScope.Branch)) {
      val review = changes.open(scope).ready()
      val repo = review.repositories.single()
      val file = repo.files.single()
      assertNull(file.patch)
      val request = rig.host.requestsFor(tag).last().payload
      assertEquals("true", request["metadataOnly"].toString())
      assertEquals(if (scope == ChangeScope.Branch) "branch-range" else "working-tree", request.string("sourceKind"))
      val patch = changes.patch(review, repo, file).ready()
      val payload = rig.host.requestsFor(tag).last().payload
      assertNull(payload["metadataOnly"])
      assertEquals("main", payload.string("baseRef"))
      assertNull(changes.revalidate(review, repo, file, patch))
      rig.world.diffText = rig.world.diffText.replace("+Aa", "+BB")
      assertEquals(Problem.Stale, changes.revalidate(review, repo, file, patch))
      rig.world.diffText = rig.world.diffText.replace("+BB", "+Aa")
    }
    rig.world.legacyTools = true
    val inline = changes.open(ChangeScope.Uncommitted).ready()
    assertNotNull(inline.repositories.single().files.single().patch)
    rig.host.unsupported = setOf(tag)
    assertEquals(Problem.Unsupported, assertIs<Read.Failed>(changes.open(ChangeScope.Branch)).problem)
    rig.host.unsupported = emptySet()
    rig.host.denied = setOf(tag)
    assertEquals(Problem.Denied, assertIs<Read.Failed>(changes.open(ChangeScope.Branch)).problem)
    tools.close()
    rig.assertQuiet()
  }

  @Test
  fun deferredHeadIsAPatchPlaceholderOnlyWhenReusingABranchMergeBase() = runTest {
    val rig = paired()
    val ref = rig.ref(1)
    val tools = rig.core.tools(ref.environmentId)
    val changes = Changes(tools, assertNotNull(tools.workspace(ref.threadId)))
    val tag = "review.getDiffPreview"
    var branch = "feature"
    var mergeBase: String? = "abc"
    var patchHead = "HEAD"
    rig.host.onCall(tag) { request ->
      val metadata = request.payload["file"] == null
      val head = if (metadata) branch else patchHead
      val diff = if (metadata) "" else rig.world.diffText
      Reply.Success(Json.parseToJsonElement("""{"cwd":${request.payload["cwd"]},"generatedAt":"2026-12-15T08:00:00.000Z","sources":[{
        "id":"branch-range","kind":"branch-range","title":"Changes vs main","baseRef":"main","headRef":"$head","mergeBase":${JsonPrimitive(mergeBase)},
        "files":[{"path":"demo.txt","previousPath":null,"additions":1,"deletions":1,"fingerprint":"same"}],
        "patchesDeferred":$metadata,"diff":${JsonPrimitive(diff)},"diffHash":"same","truncated":false}]}"""))
    }
    val review = changes.open(ChangeScope.Branch).ready()
    val repo = review.repositories.single()
    val file = repo.files.single()
    val patch = changes.patch(review, repo, file).ready()
    assertEquals("abc", rig.host.requestsFor(tag).last().payload.string("mergeBase"))
    assertNull(changes.revalidate(review, repo, file, patch))
    val quote = patch.quote(repo, patch.hunks.single(), Side.New, 1..1, review.scope, "")
    assertTrue(assertNotNull(quote).contains("main · abc · feature"))
    branch = "another"
    assertEquals(Problem.Stale, changes.revalidate(review, repo, file, patch))
    patchHead = "another"
    assertEquals(Problem.Stale, assertIs<Read.Failed>(changes.patch(review, repo, file)).problem)
    patchHead = "HEAD"
    mergeBase = null
    val unpinned = changes.open(ChangeScope.Branch).ready()
    val folder = unpinned.repositories.single()
    assertEquals(Problem.Stale, assertIs<Read.Failed>(changes.patch(unpinned, folder, folder.files.single())).problem)
    tools.close()
    rig.assertQuiet()
  }

  @Test
  fun turnUsesFullForOneAndTheActualPrecedingOrdinalAcrossGaps() = runTest {
    val rig = paired()
    val ref = rig.ref(1)
    val tools = rig.core.tools(ref.environmentId)
    val changes = Changes(tools, assertNotNull(tools.workspace(ref.threadId)))
    val id = ref.threadId.value
    rig.world.projectionFields = mapOf(
      "checkpoints" to Json.parseToJsonElement("""[
        {"threadId":"$id","id":"c1","scopeId":"s","ref":"ref1","status":"ready","runId":"r1","appRunOrdinal":1,"files":[]},
        {"threadId":"$id","id":"c7","scopeId":"s","ref":"ref7","status":"missing","runId":"r7","appRunOrdinal":7,"files":[]},
        {"threadId":"$id","id":"lib7","scopeId":"lib","ref":"lib-ref","status":"ready","runId":"r7","appRunOrdinal":null,
         "files":[{"path":"demo.txt","kind":"modified","additions":1,"deletions":1}]}
      ]"""),
      "checkpointScopes" to Json.parseToJsonElement("""[{"threadId":"$id","id":"lib","cwd":"/lib","repositoryPath":"/lib"}]"""),
    )
    val turns = changes.turns().ready()
    assertEquals(listOf(7L, 1L), turns.map { it.number })
    val review = changes.open(ChangeScope.Turn(), turns).ready()
    assertEquals(7L, review.turn?.number)
    assertTrue(review.truncated)
    assertEquals("6", rig.host.requestsFor("orchestration.getTurnDiff").single().payload["fromTurnCount"].toString())
    changes.open(ChangeScope.Turn(1), turns).ready()
    assertEquals("1", rig.host.requestsFor("orchestration.getFullThreadDiff").single().payload["toTurnCount"].toString())
    tools.close()
    rig.assertQuiet()
  }
}
