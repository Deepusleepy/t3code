package dev.deepu.fast.core.reduce

import dev.deepu.fast.core.EnvironmentId
import dev.deepu.fast.core.ThreadId
import dev.deepu.fast.core.domain.RawJson
import dev.deepu.fast.core.domain.ShellLocation
import dev.deepu.fast.core.domain.ThreadReference
import dev.deepu.fast.core.domain.Timestamp
import dev.deepu.fast.core.domain.Seq
import dev.deepu.fast.core.domain.ShellState
import dev.deepu.fast.core.domain.ShellStreamValue
import dev.deepu.fast.core.testing.shellValues
import dev.deepu.fast.core.testing.Golden
import dev.deepu.fast.core.testing.replacing
import dev.deepu.fast.core.wire.ShellStreamCodec
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

class ShellReducerTest {
  private fun applied(state: ShellState?, name: String): ShellState {
    var next = state
    for (value in shellValues(name)) {
      when (val result = ShellReducer.reduce(next, value)) {
        is ShellReduction.Applied -> next = result.state
        ShellReduction.Unchanged -> Unit
        ShellReduction.SnapshotRequired -> error("$name asked for a snapshot")
      }
    }
    return next!!
  }

  private val listed = applied(null, "shell/snapshot")

  @Test
  fun deltasMoveTheListAndItsSequence() {
    assertEquals(Seq(40), listed.cursor)
    val updated = applied(applied(listed, "shell/project-updated"), "shell/thread-updated")
    assertEquals(Seq(42), updated.cursor)
    val patched = applied(updated, "shell/thread-patched")
    assertEquals("Updated", patched.threads["t1"]!!.title)
    assertNull(patched.threads["t1"]!!.pendingRequest)
    assertEquals(Seq(44), applied(patched, "shell/cursor").cursor)
    val removed = applied(applied(patched, "shell/thread-removed"), "shell/project-removed")
    assertNull(removed.threads["t1"])
    assertNull(removed.projects["p1"])
    assertEquals(Seq(46), removed.cursor)
  }

  @Test
  fun archiveMoveDropsTheRowFromTheActiveList() {
    assertNotNull(listed.threads["t1"])
    val moved = applied(listed, "shell/thread-archived-move")
    assertNull(moved.threads["t1"])
    assertEquals(Seq(51), moved.cursor)
  }

  @Test
  fun deltaAtOrBelowTheSequenceChangesNothing() {
    val ahead = applied(listed, "shell/thread-archived-move")
    for (name in listOf("shell/thread-updated", "shell/thread-patched", "shell/cursor", "shell/thread-removed", "shell/project-removed")) {
      assertEquals(ShellReduction.Unchanged, ShellReducer.reduce(ahead, shellValues(name).single()), name)
    }
  }

  @Test
  fun deltaTheListCannotAbsorbAsksForASnapshot() {
    assertEquals(ShellReduction.SnapshotRequired, ShellReducer.reduce(null, shellValues("shell/thread-updated").single()))
    assertEquals(ShellReduction.SnapshotRequired, ShellReducer.reduce(applied(null, "shell/empty-baseline"), shellValues("shell/thread-patched").single()))
    assertEquals(ShellReduction.SnapshotRequired, ShellReducer.reduce(listed, ShellStreamValue.SnapshotRequired))
  }

  @Test
  fun synchronizedMarkerChangesNothing() {
    assertEquals(ShellReduction.Unchanged, ShellReducer.reduce(listed, shellValues("shell/synchronized-through").single()))
  }
  private fun shellValue(name: String, vararg path: String, value: JsonElement?): ShellStreamValue =
    ShellStreamCodec().decode(Golden.values(name).single().replacing(*path, value = value).toString())

  private val appIdentity = JsonObject(mapOf("name" to JsonPrimitive("app")))

  private fun refresh(project: JsonObject, roots: List<String>): ShellStreamValue {
    val refresh = Golden.values("shell/refresh-only").single()
    return ShellStreamCodec().decode(
      refresh.replacing("snapshot", "projects", value = JsonArray(listOf(project))).replacing("resolvedRepositoryIdentityRoots", value = JsonArray(roots.map(::JsonPrimitive))).toString(),
    )
  }

  private val heldProject = (Golden.values("shell/refresh-only").single().getValue("snapshot") as JsonObject).let { (it.getValue("projects") as JsonArray)[0] as JsonObject }

  private fun ShellState.after(value: ShellStreamValue): ShellState = assertIs<ShellReduction.Applied>(ShellReducer.reduce(this, value)).state

  @Test
  fun archiveLocatedRemovalOrPatchDropsTheRow() {
    val removed = listed.after(shellValue("shell/thread-removed", "location", value = JsonPrimitive("archive")))
    assertNull(removed.threads["t1"])
    assertEquals(Seq(45), removed.cursor)
    val patched = listed.after(shellValue("shell/thread-patched", "location", value = JsonPrimitive("archive")))
    assertNull(patched.threads["t1"])
    assertEquals(Seq(43), patched.cursor)
  }

  @Test
  fun projectUpdateWithANullIdentityKeepsTheResolvedOneForTheSameRoot() {
    val enriched = listed.after(refresh(heldProject.replacing("repositoryIdentity", value = appIdentity), listOf("/work/app")))
    assertEquals(RawJson(appIdentity.toString()), enriched.projects["p1"]!!.repositoryIdentity)
    val nulled = enriched.after(shellValue("shell/project-updated", "project", "repositoryIdentity", value = JsonNull))
    assertEquals(RawJson(appIdentity.toString()), nulled.projects["p1"]!!.repositoryIdentity)
    val moved = nulled.after(shellValue("shell/project-updated", "project", "workspaceRoot", value = JsonPrimitive("/work/elsewhere")).let { (it as ShellStreamValue.ProjectUpdated).copy(sequence = Seq(99)) })
    assertNull(moved.projects["p1"]!!.repositoryIdentity)
  }

  @Test
  fun ordinarySnapshotKeepsAResolvedIdentityForTheSameProjectAndRoot() {
    val enriched = listed.after(refresh(heldProject.replacing("repositoryIdentity", value = appIdentity), listOf("/work/app")))
    val again = enriched.after(shellValues("shell/snapshot").single())
    assertEquals(RawJson(appIdentity.toString()), again.projects["p1"]!!.repositoryIdentity)
  }

  @Test
  fun identityRefreshMatchesProjectsByIdAndRootAndFillsUnresolvedGaps() {
    val stranger = heldProject.replacing("id", value = "p9").replacing("repositoryIdentity", value = appIdentity)
    assertEquals(ShellReduction.Unchanged, ShellReducer.reduce(listed, refresh(stranger, listOf("/work/app"))))
    val unresolved = listed.after(refresh(heldProject.replacing("repositoryIdentity", value = appIdentity), emptyList()))
    assertEquals(RawJson(appIdentity.toString()), unresolved.projects["p1"]!!.repositoryIdentity)
    val cleared = unresolved.after(refresh(heldProject.replacing("repositoryIdentity", value = JsonNull), listOf("/work/app")))
    assertNull(cleared.projects["p1"]!!.repositoryIdentity)
  }

  @Test
  fun anIdentityRefreshThatChangesNothingKeepsTheState() {
    val same = heldProject.replacing("repositoryIdentity", value = appIdentity)
    assertEquals(ShellReduction.Unchanged, ShellReducer.reduce(null, refresh(same, listOf("/work/app"))))
    val enriched = listed.after(refresh(same, listOf("/work/app")))
    assertEquals(ShellReduction.Unchanged, ShellReducer.reduce(enriched, refresh(same, listOf("/work/app"))))
    assertEquals(ShellReduction.Unchanged, ShellReducer.reduce(enriched, refresh(same, emptyList())))
  }

  @Test
  fun onlyACompletedDepartureLinksTheSourceToItsDestination() {
    fun handoff(state: String) = JsonObject(mapOf(
      "state" to JsonPrimitive(state), "threadId" to JsonPrimitive("target"), "environmentId" to JsonPrimitive("away"),
    ))
    val moved = listed.after(shellValue("shell/thread-updated", "thread", "handoff", value = handoff("departed")))
    assertEquals(ThreadReference(ThreadId("target"), EnvironmentId("away"), null), moved.threads["t1"]?.departedTo)
    val pending = moved.after(shellValue("shell/thread-patched", "patch", "handoff", value = handoff("departing")))
    assertNull(pending.threads["t1"]?.departedTo)
  }

  @Test
  fun staleSnapshotsAndUpdatesKeepTheKnownMoveUntilArchiveOrDeletion() {
    val source = ThreadReference(ThreadId("earlier"), EnvironmentId("other"), null)
    val original = listed.threads["t1"]!!
    val moved = original.copy(movedFrom = source)
    val seen = listed.after(ShellStreamValue.ThreadUpdated(Seq(41), ShellLocation.Active, moved))
    val stale = seen.after(ShellStreamValue.Snapshot(Seq(42), listed.projects, listed.threads, null))
    assertEquals(source, stale.threads["t1"]?.movedFrom)
    val refreshed = stale.after(ShellStreamValue.ThreadUpdated(Seq(43), ShellLocation.Active, original))
    assertEquals(source, refreshed.threads["t1"]?.movedFrom)
    val archived = refreshed.after(ShellStreamValue.ThreadUpdated(Seq(44), ShellLocation.Archive, original))
    assertNull(archived.threads["t1"])
    val deleted = refreshed.after(ShellStreamValue.ThreadRemoved(Seq(44), ShellLocation.Active, original.id, deleted = true))
    assertNull(deleted.threads["t1"])
    val replacement = original.copy(createdAt = Timestamp(123))
    assertNull(refreshed.after(ShellStreamValue.ThreadUpdated(Seq(44), ShellLocation.Active, replacement)).threads["t1"]?.movedFrom)
  }
}
