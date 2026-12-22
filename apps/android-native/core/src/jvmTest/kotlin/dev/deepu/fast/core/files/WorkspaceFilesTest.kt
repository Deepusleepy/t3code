package dev.deepu.fast.core.files

import dev.deepu.fast.core.EnvironmentId
import dev.deepu.fast.core.fakehost.FakeAttachments
import dev.deepu.fast.core.fakehost.FakeFiles
import dev.deepu.fast.core.fakehost.FakeWorld
import dev.deepu.fast.core.fakehost.Reply
import dev.deepu.fast.core.fakehost.longSource
import dev.deepu.fast.core.net.FileBlobs
import dev.deepu.fast.core.runtime.CoreRig
import java.io.File
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonPrimitive

@OptIn(ExperimentalCoroutinesApi::class)
class WorkspaceFilesTest {
  private val env = EnvironmentId(FakeWorld.ENVIRONMENT)

  private class Rig(val test: TestScope, val core: CoreRig) {
    val disk = core.world.files
    val workspace = Workspace(core.ref(0).environmentId, core.ref(0).threadId, ROOT)
    val files = core.core.files(workspace)

    fun asked(tag: String) = core.host.requestsFor(tag).size

    fun names(folder: String): List<String>? = files.folders.value[folder]?.entries?.map { it.name }

    fun <T> watch(flow: Flow<T>): Pair<List<T>, Job> {
      val seen = ArrayList<T>()
      return seen to test.backgroundScope.launch { flow.collect { seen += it } }
    }

    fun opened(path: String, on: WorkspaceFiles = files): List<FileView> {
      val (seen, job) = watch(on.open(path))
      core.pass()
      assertTrue(job.isCompleted)
      return seen
    }
  }

  private suspend fun TestScope.rig(seed: FakeFiles.() -> Unit = {}): Rig {
    val core = CoreRig(this)
    core.world.files.root(ROOT)
    core.world.files.seed()
    core.blobs = FileBlobs({ core.world.attachments.transport }, File(core.temp.dir, "images"), File(core.temp.dir, "image-cache"), io = StandardTestDispatcher(testScheduler))
    core.start()
    core.pair()
    core.pass()
    return Rig(this, core)
  }

  private fun text(view: FileView): FileContent.Text = assertIs<FileContent.Text>(view.content)

  @Test
  fun aFolderIsReadOnlyWhenAskedAndSeenAgainItShowsAtOnceWhileTheHostIsAskedAnew() = runTest {
    val rig = rig {
      write("$ROOT/src/file10.ts", "")
      write("$ROOT/src/file2.ts", "")
      write("$ROOT/src/Zed/a.ts", "")
      write("$ROOT/README.md", "")
      write("$ROOT/dist/a.js", "")
      write("$ROOT/.git/HEAD", "")
      ignore("$ROOT/dist")
    }
    assertEquals(0, rig.asked(FakeFiles.LIST))
    rig.files.read("")
    rig.files.read("")
    rig.core.pass()
    assertEquals(1, rig.asked(FakeFiles.LIST))
    assertEquals(listOf("dist", "src", "README.md"), rig.names(""))
    assertEquals(listOf(true, false, false), rig.files.folders.value[""]!!.entries!!.map { it.ignored })
    rig.files.read("src")
    rig.core.pass()
    assertEquals(listOf("Zed", "file2.ts", "file10.ts"), rig.names("src"))

    rig.files.close()
    rig.disk.write("$ROOT/src/new.ts", "")
    val again = rig.core.core.files(rig.workspace)
    assertEquals(listOf("Zed", "file2.ts", "file10.ts"), again.folders.value["src"]?.entries?.map { it.name })
    again.read("src")
    assertEquals(3, again.folders.value["src"]?.entries?.size)
    rig.core.pass()
    assertEquals(4, again.folders.value["src"]?.entries?.size)

    rig.disk.delete("$ROOT/src")
    again.read("")
    rig.core.pass()
    assertNull(again.folders.value["src"], "a folder that is gone is forgotten with its parent's answer")
    rig.core.assertQuiet()
  }

  @Test
  fun theHostsReasonsForNotAnsweringAreToldApart() = runTest {
    val rig = rig {
      write("$ROOT/a.bin", byteArrayOf(1, 0, 2))
      write("$ROOT/latin.txt", byteArrayOf(0x63, 0xE9.toByte()))
      write("$ROOT/secret.txt", "x")
      write("$ROOT/src/a.ts", "")
      write("/etc/hosts", "127.0.0.1 localhost\n")
      forbid("$ROOT/secret.txt")
    }
    fun problem(path: String) = rig.opened(path).last().also { assertNull(it.content, path) }.problem
    assertEquals(FileProblem.Binary, problem("a.bin"))
    assertEquals(FileProblem.Binary, problem("latin.txt"))
    assertEquals(FileProblem.Forbidden, problem("secret.txt"))
    assertEquals(FileProblem.Missing, problem("gone.ts"))
    assertEquals(FileProblem.NotAFile, problem("src"))
    assertEquals(FileProblem.Missing, problem("gone.png"))
    val moved = rig.core.core.files(rig.workspace.copy(root = "/work/removed"))
    moved.read("")
    rig.core.pass()
    assertEquals(FileProblem.WorkspaceMissing, moved.folders.value[""]?.problem)
    assertEquals(FileProblem.Missing, rig.opened("a.ts", moved).last().problem)
    rig.core.assertQuiet()
  }

  @Test
  fun aFileOutsideTheWorkspaceSaysSoHoweverItIsReached() = runTest {
    val rig = rig {
      write("$ROOT/a.ts", "")
      write("/etc/hosts", "127.0.0.1 localhost\n")
      write("/shared/sub/b.ts", "b")
      write("/shared/config.ts", "shared")
      write("$ROOT/config.ts", "mine")
      link("$ROOT/link", "/shared/sub")
    }
    fun opened(link: String) = text(rig.opened(FileLinks.placeIn(ROOT, null, link)!!).last())
    assertEquals(listOf(false, true, true, true), listOf("a.ts", "/etc/hosts", "../../etc/hosts", "link/b.ts").map { opened(it).outside })
    val beside = opened("$ROOT/link/../config.ts")
    assertEquals("shared" to true, beside.source.text to beside.outside)
    rig.core.assertQuiet()
  }

  @Test
  fun theFolderAThreadWorksInIsKnownAndFollowsAMove() = runTest {
    val rig = rig()
    val (seen, _) = rig.watch(rig.core.core.folderOf(rig.core.ref(0)))
    rig.core.settle()
    assertEquals(ROOT, seen.last()?.root)
    rig.core.world.move(rig.core.ref(0).threadId.value, "/work/trees/a")
    rig.core.pass()
    assertEquals(listOf(ROOT, "/work/trees/a"), seen.mapNotNull { it?.root }.distinct())
  }

  @Test
  fun aFileSeenBeforeShowsAtOnceStaysWhenTheHostCannotAnswerAndGoesWhenItIsDeleted() = runTest {
    val rig = rig { write("$ROOT/a.ts", "one\n") }
    assertEquals(listOf(null, "one\n"), rig.opened("a.ts").map { (it.content as? FileContent.Text)?.source?.text })
    rig.core.pass(5_000)
    val same = rig.opened("a.ts")
    assertSame(same.first().content, same.last().content, "an unchanged file is not laid out again")

    rig.disk.write("$ROOT/a.ts", "two\n")
    rig.core.pass(5_000)
    assertEquals(listOf("one\n", "two\n"), rig.opened("a.ts").map { text(it).source.text })

    rig.core.pass(5_000)
    rig.disk.enabled = false
    val unanswered = rig.opened("a.ts").last()
    assertEquals("two\n", text(unanswered).source.text)
    assertEquals(FileProblem.NoAnswer, unanswered.problem)

    rig.disk.enabled = true
    rig.disk.delete("$ROOT/a.ts")
    rig.core.pass(5_000)
    val gone = rig.opened("a.ts").last()
    assertEquals(null to FileProblem.Missing, gone.content to gone.problem)
  }

  @Test
  fun aFingerOnAFileStartsItsReadAndTheTapJoinsIt() = runTest {
    val rig = rig {
      write("$ROOT/a.ts", "one\n")
      write("$ROOT/b.ts", "b\n")
    }
    rig.core.host.latencyMs = 40
    rig.files.warm("a.ts")
    rig.core.pass(30)
    val screen = rig.core.core.files(rig.workspace)
    val (seen, _) = rig.watch(screen.open("a.ts"))
    rig.core.settle()
    rig.files.close()
    rig.core.pass(60)
    assertEquals("one\n", text(seen.last()).source.text)
    rig.files.warm("b.ts")
    rig.core.pass(200)
    assertEquals("b\n", text(rig.opened("b.ts", screen).single()).source.text)
    assertEquals(2, rig.asked(FakeFiles.READ))

    rig.core.pass(5_000)
    screen.warm("b.ts")
    screen.cool("b.ts")
    rig.core.pass(200)
    screen.close()
    assertEquals(2, rig.asked(FakeFiles.READ), "a finger gone before the request left asks nothing")
  }

  @Test
  fun leavingAFileRightAfterItsTapEndsTheReadTheFingerStarted() = runTest {
    val rig = rig { write("$ROOT/a.ts", "one\n") }
    rig.core.host.latencyMs = 40
    rig.files.warm("a.ts")
    rig.core.pass(10)
    val (_, screen) = rig.watch(rig.files.open("a.ts"))
    rig.core.pass(10)
    screen.cancel()
    rig.core.pass(500)
    assertNull(rig.opened("a.ts").first().content)
    assertEquals(2, rig.asked(FakeFiles.READ))
  }

  @Test
  fun aFileOverOneMegabyteShowsItsBeginningThenAllOfItAndAnEvenLargerOneSaysItIsCut() = runTest {
    val long = longSource(40_000)
    val rig = rig {
      write("$ROOT/long.ts", long)
      write("$ROOT/huge.log", "0123456789abcdef\n".repeat(600_000))
    }
    val views = rig.opened("long.ts")
    assertTrue(text(views[1]).partial && views[1].reading)
    assertTrue(long.startsWith(text(views[1]).source.text))
    val whole = text(views.last())
    assertEquals(false to long, whole.partial to whole.source.text)
    rig.core.pass(5_000)
    assertSame(whole, rig.opened("long.ts").last().content, "the host's revision says it is unchanged")

    val huge = text(rig.opened("huge.log").last())
    assertEquals(true to 10_200_000L, huge.partial to huge.byteLength)
    assertEquals(FakeFiles.READ_BYTES, huge.source.text.length)
    rig.core.assertQuiet()
  }

  @Test
  fun anImageIsFetchedOnceAndAgainOnlyWhenItChanges() = runTest {
    val first = ByteArray(900) { it.toByte() }
    val rig = rig { write("$ROOT/a.png", first) }
    fun shown() = File(assertIs<FileContent.Picture>(rig.opened("a.png").last().content).file)
    val file = shown()
    assertContentEquals(first, file.readBytes())
    val stamp = file.lastModified()
    rig.core.pass(5_000)
    assertEquals(file, shown())
    assertTrue(file.lastModified() >= stamp)
    rig.disk.write("$ROOT/a.png", ByteArray(500) { 7 })
    rig.core.pass(5_000)
    assertNotEquals(file, shown())
    assertEquals(3, rig.asked(FakeAttachments.ASSET))
    rig.core.core.forget(env)
    assertTrue(!file.exists(), "forgetting the host removes what was fetched from it")
  }

  @Test
  fun searchAnswersTheLastQueryTypedAndNeverShowsAnOlderAnswer() = runTest {
    val rig = rig {
      write("$ROOT/src/FeedList.tsx", "")
      write("$ROOT/src/feed/index.ts", "")
      write("$ROOT/src/other.ts", "")
      write("$ROOT/dist/feed.js", "")
      ignore("$ROOT/dist")
    }
    rig.core.host.latencyMs = 50
    val query = MutableStateFlow("")
    val (seen, _) = rig.watch(rig.files.search(query))
    for (typed in listOf("f", "fe", "fee", " feed ")) {
      query.value = typed
      rig.core.pass(20)
    }
    rig.core.pass(500)
    assertEquals(1, rig.asked(FakeFiles.SEARCH), "letters typed faster than the pause ask once")
    assertEquals("feed", seen.last().query)
    assertEquals(listOf("src/feed", "src/FeedList.tsx", "src/feed/index.ts"), seen.last().entries.map { it.path })

    query.value = "other"
    rig.core.pass(100)
    assertTrue(seen.last().searching && seen.last().entries.size == 3, "the earlier answer stays while the next is out")
    query.value = "nothing-like-it"
    rig.core.pass(500)
    assertTrue(seen.none { it.query == "other" && !it.searching })
    assertEquals(emptyList(), seen.last().entries)

    val asked = rig.asked(FakeFiles.SEARCH)
    query.value = "feed"
    rig.core.settle()
    assertEquals(3, seen.last().entries.size, "a query answered before shows its answer at once")
    query.value = ""
    rig.core.pass(500)
    assertEquals(SearchModel.EMPTY, seen.last())
    assertEquals(asked, rig.asked(FakeFiles.SEARCH))
  }

  @Test
  fun memoryKeepsRecentFilesOnlyAndLetsThemGoWhenTheSystemAsks() = runTest {
    val rig = rig { for (n in 1..20) write("$ROOT/f$n.ts", "$n".repeat(1_000)) }
    for (n in 1..20) rig.opened("f$n.ts")
    rig.core.pass(5_000)
    assertNull(rig.watch(rig.files.open("f1.ts")).also { rig.core.settle() }.first.first().content)
    assertTrue(rig.watch(rig.files.open("f20.ts")).also { rig.core.settle() }.first.first().content != null)
    rig.core.pass()
    rig.files.read("")
    rig.core.pass()
    rig.core.core.trimMemory(dev.deepu.fast.core.runtime.MemoryPressure.Low)
    assertNull(rig.watch(rig.files.open("f20.ts")).also { rig.core.settle() }.first.first().content)
    assertEquals(20, rig.names("")?.size, "an open screen keeps its folders")
  }

  @Test
  fun aQuoteJoinsTheThreadsUnsentMessageAndIsThereWhenItOpens() = runTest {
    val rig = rig()
    val ref = rig.core.ref(1)
    rig.core.storeDraft(ref, "Look at this:")
    assertTrue(rig.core.core.addToDraft(ref, "`a.ts:1`"))
    assertTrue(rig.core.core.addToDraft(ref, "`b.ts:2`"))
    rig.core.pass(5_000)
    assertEquals("Look at this:\n\n`a.ts:1`\n\n`b.ts:2`", rig.core.stored(ref).first?.text)
    assertEquals(false, rig.core.core.addToDraft(ref.copy(environmentId = EnvironmentId("gone")), "x"))
  }

  @Test
  fun aHostThatNeverAnswersAFolderLeavesItReadableAgain() = runTest {
    val rig = rig { write("$ROOT/a.ts", "") }
    rig.core.host.onCall(FakeFiles.LIST) { Reply.Fail(kotlinx.serialization.json.JsonObject(mapOf("_tag" to JsonPrimitive("ProjectListEntriesError"), "message" to JsonPrimitive("no"), "failure" to JsonPrimitive("directory_list_failed")))) }
    rig.files.read("")
    rig.core.pass()
    assertEquals(Folder(null, reading = false, FileProblem.Failed), rig.files.folders.value[""])
    rig.disk.write("$ROOT/b.ts", "")
    rig.files.read("")
    assertEquals(true, rig.files.folders.value[""]?.reading)
  }

  private companion object {
    const val ROOT = "/work/project-app"
  }
}
