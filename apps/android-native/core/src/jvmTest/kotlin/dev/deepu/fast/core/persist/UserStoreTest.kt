package dev.deepu.fast.core.persist

import androidx.sqlite.driver.bundled.BundledSQLiteDriver
import androidx.sqlite.execSQL
import dev.deepu.fast.core.EnvironmentId
import dev.deepu.fast.core.ThreadId
import dev.deepu.fast.core.outbox.SubmitResult
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runTest

class UserStoreTest {
  private val env = EnvironmentId("e1")
  private val thread = ThreadId("t1")

  private fun submission(id: String, revision: Long, text: String = "hello", gen: Long = 1) =
    NewSubmission(OperationId(id), env, gen, thread, "m-$id", text, revision, "c-$id", """{"commandId":"c-$id","text":"$text"}""", 5)

  @Test
  fun generationsAreNeverReusedAcrossRepairAndForget() = runTest {
    val storage = TempStorage().open(backgroundScope, StandardTestDispatcher(testScheduler))
    val first = storage.pair("e1").owner.gen
    val repaired = storage.pair("e1").owner.gen
    storage.forgetHost(env)
    val again = storage.pair("e1").owner.gen
    val other = storage.pair("e2").owner.gen
    assertEquals(4, listOf(first, repaired, again, other).toSet().size)
    assertTrue(first < repaired && repaired < again && again < other)
    storage.close()
  }

  @Test
  fun aSendClearsOnlyTheDraftRevisionItCommitted() = runTest {
    val storage = TempStorage().open(backgroundScope, StandardTestDispatcher(testScheduler))
    storage.pair("e1")
    val user = storage.user
    assertTrue(user.saveDraft(env, thread, 1, "hello"))
    assertTrue(user.saveDraft(env, thread, 2, "hello wor"))
    assertIs<SubmitResult.Submitted>(user.submit(submission("a", 1)))
    assertEquals("hello wor", user.draft(env, thread)?.text)
    assertIs<SubmitResult.Submitted>(user.submit(submission("b", 2)))
    assertNull(user.draft(env, thread)?.text)
    storage.close()
  }

  @Test
  fun aDelayedAutosaveNeverResurrectsSentText() = runTest {
    val storage = TempStorage().open(backgroundScope, StandardTestDispatcher(testScheduler))
    storage.pair("e1")
    val user = storage.user
    assertIs<SubmitResult.Submitted>(user.submit(submission("a", 3)))
    assertEquals(false, user.saveDraft(env, thread, 3, "hello"))
    assertEquals(false, user.saveDraft(env, thread, 2, "hel"))
    assertNull(user.draft(env, thread)?.text)
    assertTrue(user.saveDraft(env, thread, 4, "next"))
    assertEquals("next", user.draft(env, thread)?.text)
    storage.close()
  }

  @Test
  fun aDoubleTapOnOneRevisionEnqueuesOnceEvenAfterTheFirstIsGone() = runTest {
    val storage = TempStorage().open(backgroundScope, StandardTestDispatcher(testScheduler))
    storage.pair("e1")
    val user = storage.user
    assertIs<SubmitResult.Submitted>(user.submit(submission("a", 1)))
    assertEquals(SubmitResult.Duplicate(OperationId("a")), user.submit(submission("b", 1)))
    user.delete(OperationId("a"))
    assertEquals(SubmitResult.Duplicate(OperationId("a")), user.submit(submission("c", 1)))
    assertEquals(SubmitResult.Stale, user.submit(submission("d", 0)))
    assertEquals(emptyList(), user.operations(env))
    assertEquals(SentRevision(1, OperationId("a")), user.draft(env, thread)?.sent)
    storage.close()
  }

  @Test
  fun submissionsAreStoredOnlyThroughTheGrantTheHostHasNow() = runTest {
    val storage = TempStorage().open(backgroundScope, StandardTestDispatcher(testScheduler))
    assertEquals(SubmitResult.NotRegistered, storage.user.submit(submission("a", 1)))
    val gen = storage.pair("e1").owner.gen
    val created = storage.user.submit(submission("a", 1, gen = gen)) as SubmitResult.Submitted
    assertEquals(gen, created.operation.gen)
    assertEquals("c-a", created.operation.commandId)
    val pairedAgain = storage.pair("e1").owner.gen
    assertEquals(SubmitResult.NotRegistered, storage.user.submit(submission("b", 2, gen = gen)))
    assertEquals(listOf(OperationId("a")), storage.user.operations(env).map { it.id })
    assertIs<SubmitResult.Submitted>(storage.user.submit(submission("b", 2, gen = pairedAgain)))
    storage.close()
  }

  @Test
  fun aFileFromANewerBuildIsRefusedAndLeftIntact() = runTest {
    val temp = TempStorage()
    BundledSQLiteDriver().open(temp.paths.user).apply {
      execSQL("CREATE TABLE future(x)")
      execSQL("PRAGMA user_version=99")
      close()
    }
    val refused = assertFailsWith<UnsupportedDowngrade> { UserStore.open(BundledSQLiteDriver(), temp.paths.user, StandardTestDispatcher(testScheduler)) }
    assertEquals(99, refused.found)
    val connection = BundledSQLiteDriver().open(temp.paths.user)
    val tables = connection.prepare("SELECT name FROM sqlite_master WHERE type = 'table'").use { buildList { while (it.step()) add(it.getText(0)) } }
    connection.close()
    assertEquals(listOf("future"), tables)
  }

  @Test
  fun forwardMigrationsKeepEarlierData() = runTest {
    val temp = TempStorage()
    val v1 = listOf(Migration(1, listOf("CREATE TABLE notes(text TEXT)", "INSERT INTO notes VALUES ('kept')")))
    UserStore.openUser(BundledSQLiteDriver(), temp.paths.user, v1).close()
    val v2 = v1 + Migration(2, listOf("ALTER TABLE notes ADD COLUMN pinned INTEGER NOT NULL DEFAULT 0"))
    val sql = UserStore.openUser(BundledSQLiteDriver(), temp.paths.user, v2)
    assertEquals("kept" to 0L, sql.queryOne("SELECT text, pinned FROM notes") { it.getText(0) to it.getLong(1) })
    assertEquals(2L, sql.queryOne("PRAGMA user_version") { it.getLong(0) })
    sql.close()
  }
}
