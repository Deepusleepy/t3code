package dev.deepu.fast.app.files

import android.content.ClipboardManager
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Canvas
import android.os.SystemClock
import androidx.activity.ComponentActivity
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.platform.ViewRootForTest
import androidx.compose.ui.test.SemanticsNodeInteraction
import androidx.compose.ui.test.TouchInjectionScope
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasScrollToNodeAction
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.unit.dp
import androidx.core.content.FileProvider
import dev.deepu.fast.app.FastAppRoot
import dev.deepu.fast.app.LaunchRequest
import dev.deepu.fast.app.corePlatform
import dev.deepu.fast.app.coreScope
import dev.deepu.fast.app.fakeSocketThread
import dev.deepu.fast.app.nav.Route
import dev.deepu.fast.app.newthread.Shares
import dev.deepu.fast.app.pair.Pairings
import dev.deepu.fast.app.pairNow
import dev.deepu.fast.app.startInFront
import dev.deepu.fast.app.theme.FastThemeProvider
import dev.deepu.fast.app.theme.LightTheme
import dev.deepu.fast.app.ui.MarkdownBlocks
import dev.deepu.fast.core.attach.DocumentSource
import dev.deepu.fast.core.attach.PreparedImage
import dev.deepu.fast.core.attach.attachmentLimits
import dev.deepu.fast.core.files.FileContent
import dev.deepu.fast.core.present.SendOffer
import dev.deepu.fast.core.fakehost.FakeFiles
import dev.deepu.fast.core.fakehost.FakeHost
import dev.deepu.fast.core.fakehost.FakeWorld
import dev.deepu.fast.core.fakehost.InMemoryVault
import dev.deepu.fast.core.fakehost.Reply
import dev.deepu.fast.core.fakehost.longSource
import dev.deepu.fast.core.fakehost.writeDemo
import dev.deepu.fast.core.files.FileLink
import dev.deepu.fast.core.files.SourceRows
import dev.deepu.fast.core.files.SourceText
import dev.deepu.fast.core.files.Workspace
import dev.deepu.fast.core.files.findIn
import dev.deepu.fast.core.markdown.MarkdownParser
import dev.deepu.fast.core.net.FileBlobs
import dev.deepu.fast.core.runtime.T3Core
import java.io.File
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34])
class FilesFlowTest {
  @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

  private val scope = coreScope()
  private val socketThread = fakeSocketThread()
  private val host = FakeHost(socketThread).apply { keepsFrames = false }
  private val world = FakeWorld(host, socketThread).apply { files.writeDemo() }

  private val launches = MutableStateFlow(LaunchRequest(0))
  private lateinit var core: T3Core
  @Volatile private var aheadMs = 0L

  @After
  fun close() {
    scope.cancel()
    socketThread.cancel()
  }

  @Test
  fun downloadsBinaryDataAndOpensACsvFromTheWorkspace() {
    val bytes = byteArrayOf(1, 0, 3, 5)
    world.files.write("$ROOT/unknown.bin", bytes)
    world.files.write("$ROOT/menu.csv", "Item,Price\nTea,2")
    core = pairedCore()
    val files = core.files(workspace())
    try {
      val binary = runBlocking { withTimeout(WAIT_MS) { files.preview("unknown.bin").first { !it.reading } } }
      assertTrue(File((binary.content as FileContent.Document).file).readBytes().contentEquals(bytes))
    } finally {
      files.close()
    }
    show("menu.csv")
    waitFor("Tea")
    tap("Raw text")
    page("Tea,2").performTouchInput { tapRow(1) }
    waitFor("Line 2")
    tap("Table preview")
    waitFor("Tea")
    compose.onNode(hasText("Quote")).assertDoesNotExist()
    tap("Raw text")
    waitFor("Quote")
    page("Tea,2")
    tap("Table preview")
    compose.onNode(hasContentDescription("Find")).performClick()
    compose.onNode(hasSetTextAction()).performTextInput("Tea,2")
    waitFor("1/1")
  }

  @Test
  fun truncatedTextKeepsPathAndLineActionsWithoutExportingThePreviewAsAFile() {
    world.files.write("$ROOT/partial.txt", "a line of text\n".repeat(610_000))
    core = pairedCore()
    show("partial.txt")
    waitFor("Only the first", substring = true)
    compose.onNode(hasContentDescription("More")).performClick()
    waitFor("Copy path")
    waitFor("Go to line")
    for (action in listOf("Copy file", "Share file", "Save a copy", "Open externally")) {
      compose.onNode(hasText(action)).assertDoesNotExist()
    }
  }

  @Test
  fun sharingATableUsesTheDisplayedRevisionWithoutAskingTheHostAgain() {
    Robolectric.setupContentProvider(FileProvider::class.java)
    val displayed = "Item\tPrice\r\n\"Thé\"\t2\r\n"
    world.files.write("$ROOT/menu.tsv", displayed)
    core = pairedCore()
    show("menu.tsv")
    waitFor("Thé")
    world.files.write("$ROOT/menu.tsv", "Replacement")
    world.files.enabled = false
    compose.onNode(hasContentDescription("More")).performClick()
    tap("Share file")
    val activity = shadowOf(compose.activity)
    compose.waitUntil(WAIT_MS) { compose.runOnIdle { activity.peekNextStartedActivity() != null } }
    val chooser = activity.nextStartedActivity
    val intent = checkNotNull(chooser.getParcelableExtra(Intent.EXTRA_INTENT, Intent::class.java))
    val uri = intent.clipData!!.getItemAt(0).uri
    assertEquals(displayed, compose.activity.contentResolver.openInputStream(uri)!!.bufferedReader().use { it.readText() })
    assertEquals(1, host.requestsFor(FakeFiles.READ).size)
    assertTrue(host.requestsFor("assets.createUrl").isEmpty())
  }

  @Test
  fun sendsADocumentAsAFileThroughTheDraftAndOutbox() {
    core = pairedCore()
    val config = world.config()
    val env = config.getValue("environment").jsonObject
    val capabilities = env.getValue("capabilities").jsonObject
    val files = JsonObject(mapOf("maxUploadBytes" to JsonPrimitive(1024)))
    val updated = JsonObject(env + ("capabilities" to JsonObject(capabilities + ("fileAttachments" to files))))
    host.onCall("server.getConfig") { Reply.Success(JsonObject(config + ("environment" to updated))) }
    val ref = core.threads.value.rows.first().ref
    val thread = core.thread(ref)
    try {
      runBlocking {
        withTimeout(WAIT_MS) {
          val limits = core.attachmentLimits(ref.environmentId)
          assertEquals(1024L, limits.fileBytes)
          val path = File(compose.activity.cacheDir, "data").apply { writeText("a,b") }.path
          val source = DocumentSource(limits) { PreparedImage(path, path, "data.csv", "text/csv", 3, 0, 0) }
          assertEquals(1, thread.attach(listOf(source)).await().added)
          val held = thread.images.first { it.images.isNotEmpty() }
          val model = thread.model.first { it.composer.offer != SendOffer.Unavailable }
          checkNotNull(thread.send("Read this", model.composer, held.images))
        }
      }
      val dispatch = "orchestration.dispatchCommand"
      compose.waitUntil(WAIT_MS) { host.requestsFor(dispatch).any { it.payload.containsKey("attachments") } }
      val sent = host.requestsFor(dispatch).first { it.payload.containsKey("attachments") }.payload
      assertEquals(JsonPrimitive("file"), sent.getValue("attachments").jsonArray.single().jsonObject["type"])
      assertEquals(JsonPrimitive("file"), host.requestsFor("attachments.createUploadUrl").single().payload["type"])
    } finally {
      thread.close()
    }
  }

  @Test
  fun linesFoundInTheTreeAreQuotedIntoTheThreadsMessage() {
    openFiles()
    if (!shows("feed")) tap("src")
    waitFor("feed")
    if (!shows("FeedList.tsx")) tap("feed")
    waitFor("FeedList.tsx")
    tap("FeedList.tsx")
    val code = page("import { memo }")
    code.performTouchInput { tapRow(4) }
    waitFor("Line 5")
    code.performTouchInput { tapRow(6) }
    waitFor("Lines 5–7")
    compose.onNode(hasText("Quote")).performClick()
    compose.waitUntil(WAIT_MS) { !shows("Lines 5–7") }
    back()
    waitFor("FeedList.tsx")
    back()
    waitFor("`src/feed/FeedList.tsx:5-7`\n```tsx\nexport interface FeedListProps {\n  readonly rows: ReadonlyArray<string>;\n}\n```")
  }

  @Test
  fun aSearchedFileCanBeSearchedInsideCopiedByWordAndLeftOneStepAtATime() {
    openFiles()
    compose.onNode(hasContentDescription("Search files")).performClick()
    compose.onNode(hasSetTextAction()).performTextInput("schema")
    waitFor("schema.ts")
    tap("schema.ts")
    page("Field 1 of")
    compose.onNode(hasContentDescription("Find")).performClick()
    compose.onNode(hasSetTextAction()).performTextInput("defineField(\"field-19998\"")
    waitFor("1/1")
    page("field-19998")
    back()
    page("field-19998")

    compose.onNode(hasContentDescription("More")).performClick()
    compose.onNode(hasText("Go to line")).performClick()
    compose.onNode(hasSetTextAction()).performTextInput("1")
    compose.onNode(hasText("Go")).performClick()
    page("Field 1 of").performTouchInput {
      val afterNumbers = 26 * density + 5 * painter().cell
      down(Offset(afterNumbers + "export int".length * painter().cell, rowHeight() * 1.5f))
      advanceEventTime(1_000)
      up()
    }
    waitFor("Quote line 2")
    compose.onNode(hasText("Copy")).performClick()
    assertEquals("interface", copied())
  }

  @Test
  fun aHandleDraggedPastTheEndOfAFileKeepsItsLastCharacter() {
    world.files.write("$ROOT/note.txt", "alpha betagamma😀")
    openFiles()
    openFile("note.txt")
    page("alpha").performTouchInput { down(at(0, 8)); advanceEventTime(1_000); up() }
    waitFor("Copy")
    page("alpha").performTouchInput {
      down(at(0, 5) + Offset(painter().cell, rowHeight() / 2 + 2))
      moveTo(at(1, 12))
      moveTo(at(1, 40))
      up()
    }
    compose.waitForIdle()
    tap("Copy")
    assertEquals("😀", copied())
  }

  @Test
  fun aFileThatBecameEmptyLeavesNoLinesToQuoteAndNothingToFind() {
    openFiles()
    openFile("package.json")
    page("\"demo\"").performTouchInput { tapRow(1) }
    waitFor("Line 2")
    compose.onNode(hasContentDescription("Find")).performClick()
    waitFor("Find in file")
    world.files.write("$ROOT/package.json", "")
    aheadMs += 5_000
    compose.onNode(hasContentDescription("More")).performClick()
    tap("Load again")
    waitFor("This file is empty.")
    compose.waitForIdle()
    assertEquals(listOf(false, false, false), listOf("Line 2", "Quote", "Find in file").map { shows(it) })
  }

  @Test
  fun aThreadThatMovedTakesNoQuoteFromTheFolderItLeftAndLeadsToItsNewOne() {
    val worktree = "/work/trees/moved"
    world.files.write("$worktree/only-here.ts", "")
    openFiles()
    openFile("package.json")
    page("\"demo\"").performTouchInput { tapRow(1) }
    waitFor("Line 2")
    world.move(launches.value.thread!!.threadId.value, worktree)
    val moved = "This thread works in another folder now. Open its files"
    waitFor(moved)
    tap("Quote")
    compose.waitForIdle()
    assertEquals(true, shows("Line 2"))
    tap(moved)
    waitFor("only-here.ts")
    assertEquals(false, shows(moved))
    back()
    waitFor("Thread actions", description = true)
    assertEquals(false, shows("package.json:2", substring = true))
  }

  @Test
  fun aQuoteNamesTheWholePathWhileTheThreadsFolderCannotBeConfirmed() {
    openFiles()
    openFile("package.json")
    page("\"demo\"").performTouchInput { tapRow(1) }
    waitFor("Line 2")
    host.refuseUpgrades = 502
    host.killAll()
    compose.waitUntil(WAIT_MS) { runBlocking { core.folderOf(core.threads.value.rows.first().ref).first()?.isConfirmed == false } }
    tap("Quote")
    compose.waitUntil(WAIT_MS) { !shows("Line 2") }
    back()
    waitFor("package.json")
    back()
    waitFor("`$ROOT/package.json:2`", substring = true)
  }

  @Test
  fun aScrollThatStartsOnARowReadsNothing() {
    openFiles()
    val row = compose.onNode(hasScrollToNodeAction())
    row.performScrollToNode(hasText("package.json"))
    host.latencyMs = 300
    repeat(5) {
      compose.onAllNodes(hasText("package.json"))[0].performTouchInput {
        down(center)
        repeat(8) { moveBy(Offset(0f, if (it % 2 == 0) -9f else -6f)) }
        up()
      }
      compose.waitForIdle()
      row.performScrollToNode(hasText("package.json"))
    }
    host.latencyMs = 1
    openFile("README.md")
    page("Demo project")
    assertEquals(listOf("README.md"), host.requestsFor(FakeFiles.READ).map { (it.payload["relativePath"] as JsonPrimitive).content })
  }

  @Test
  fun aTapKeepsTheReadItsFingerStarted() {
    openFiles()
    compose.onNode(hasScrollToNodeAction()).performScrollToNode(hasText("package.json"))
    host.latencyMs = 300
    val file = compose.onAllNodes(hasText("package.json"))[0]
    file.performTouchInput { down(center); advanceEventTime(100); move() }
    compose.waitUntil(WAIT_MS) { host.requestsFor(FakeFiles.READ).size == 1 }
    file.performTouchInput { up() }
    page("\"demo\"")
    assertEquals(1, host.requestsFor(FakeFiles.READ).size)
  }

  @Test
  fun aFolderThatMayNoLongerBeReadSaysSoAboveWhatWasLastSeen() {
    openFiles()
    host.onCall(FakeFiles.LIST) { Reply.Fail(JsonObject(mapOf("_tag" to JsonPrimitive("EnvironmentAuthorizationError"), "message" to JsonPrimitive("no")))) }
    compose.onNode(hasContentDescription("Refresh")).performClick()
    waitFor("This phone may not read files on this host.", substring = true)
    assertEquals(true, shows("src"))
  }

  @Test
  fun aLinkLandsOnItsLineOnceAllOfALongFileIsHere() {
    world.files.write("$ROOT/long.ts", longSource(40_000))
    core = pairedCore()
    show("long.ts", 39_998)
    page("field-39998")
  }

  @Test
  fun aLinkLandsOnItsLineWhenAShorterCopyIsShownFirst() {
    fun lines(count: Int) = (1..count).joinToString("\n") { "row $it." }
    world.files.write("$ROOT/grown.txt", lines(50))
    core = pairedCore()
    runBlocking { core.files(workspace()).open("grown.txt").toList() }
    world.files.write("$ROOT/grown.txt", lines(400))
    aheadMs += 5_000
    show("grown.txt", 300)
    page("row 300.")
  }

  @Test
  fun findOnOneVeryLongLineDrawsOnlyWhatIsInView() {
    val text = "{\"name\":1,\"size\":22},".repeat(1_000_000 / 21)
    var layout by mutableStateOf<SourceLayout?>(null)
    lateinit var list: LazyListState
    compose.setContent {
      list = rememberLazyListState()
      FastThemeProvider(dark = false) { layout?.let { SourceView(it, list, null, 0.dp, onTouched = {}) } }
    }
    for (length in listOf(200_000, 1_000_000)) for (query in listOf("e", "name")) for (wraps in listOf(false, true)) {
      val source = SourceText(text.take(length))
      val rows = if (wraps) SourceRows.wrapped(source, 40) else SourceRows.unwrapped(source)
      val marks = Marks(source).apply { matches = runBlocking { findIn(source.text, query) } }
      compose.runOnIdle { layout = SourceLayout(marks, rows, painter(), compose.density, list) }
      val left = drawMs()
      compose.runOnIdle { layout!!.slide(Float.MAX_VALUE / 4) }
      val right = drawMs()
      println("row find-draw $length characters, \"$query\" ${marks.matches.count} times, wrapped $wraps: %.2f ms, far right %.2f ms".format(left, right))
      assertTrue("$left ms, $right ms", left < SLOW_DRAW_MS && right < SLOW_DRAW_MS)
    }
  }

  private fun drawMs(): Double {
    compose.waitForIdle()
    return compose.runOnIdle {
      val view = compose.activity.window.decorView
      val bitmap = Bitmap.createBitmap(view.width, view.height, Bitmap.Config.ARGB_8888)
      List(5) {
        val from = System.nanoTime()
        view.draw(Canvas(bitmap))
        (System.nanoTime() - from) / 1e6
      }.min()
    }
  }

  @Test
  fun aDragOverTheLineNumbersChoosesEveryLineItPasses() {
    openFiles()
    compose.onNode(hasScrollToNodeAction()).performScrollToNode(hasText("package.json"))
    tap("package.json")
    page("\"demo\"").performTouchInput {
      down(Offset(4f, rowHeight() * 1.5f))
      moveTo(Offset(4f, rowHeight() * 2.5f))
      moveTo(Offset(4f, rowHeight() * 5.5f))
      up()
    }
    waitFor("Lines 2–6")
  }

  @Test
  fun aSubagentsApprovalIsOneTapAwayWhileAFileIsOpen() {
    openFiles()
    compose.onNode(hasScrollToNodeAction()).performScrollToNode(hasText("package.json"))
    tap("package.json")
    page("\"demo\"")
    val (parent, child) = core.threads.value.rows.map { it.ref.threadId.value }
    world.nest(child, parent)
    world.ask(child, listOf("r1" to "rm -rf build"))
    waitFor("This thread needs your approval")
    tap("This thread needs your approval")
    waitFor("rm -rf build", substring = true)
    world.resolve(child, "r1")
    compose.waitUntil(WAIT_MS) { !shows("rm -rf build", substring = true) }
  }

  @Test
  fun filesNamedInAReplyOpenAndEverythingElseStaysAsItWas() {
    val opened = ArrayList<FileLink>()
    val blocks = MarkdownParser.parse("[feed](src/feed/FeedList.tsx#L10-L12)\n\n`src/a.ts:7`\n\n`/compact`\n\n`src/first.ts:1` and then `src/second.ts:2`\n\n[site](https://example.com/a.ts)")
    compose.setContent {
      FastThemeProvider(dark = false) {
        CompositionLocalProvider(LocalFileLinks provides { opened += it }) { MarkdownBlocks(blocks, LightTheme.assistantMd) }
      }
    }
    for (text in listOf("feed", "src/a.ts:7", "/compact")) compose.onNode(hasText(text)).performTouchInput { down(Offset(8f, height / 2f)); up() }
    val both = compose.onNode(hasText("and then", substring = true))
    for (x in listOf(0.05f, 0.5f, 0.95f)) both.performTouchInput { down(Offset(width * x, height / 2f)); up() }
    compose.waitForIdle()
    assertEquals(listOf(FileLink("src/feed/FeedList.tsx", 10, 12), FileLink("src/a.ts", 7), FileLink("src/first.ts", 1), FileLink("src/second.ts", 2)), opened)
  }

  @Test
  fun aScreenReaderCanReadAReplyThatNamesHundredsOfFiles() {
    val blocks = MarkdownParser.parse((1..200).joinToString(", ") { "`src/f$it.ts:$it`" })
    compose.setContent {
      FastThemeProvider(dark = false) {
        CompositionLocalProvider(LocalFileLinks provides {}) { MarkdownBlocks(blocks, LightTheme.assistantMd) }
      }
    }
    val reply = compose.onNode(hasText("src/f1.ts", substring = true)).fetchSemanticsNode()
    val actions = (reply.root as ViewRootForTest).view.accessibilityNodeProvider.createAccessibilityNodeInfo(reply.id)!!.actionList.mapNotNull { it.label?.toString() }.filter { it.startsWith("Open ") }
    assertEquals("Open src/f1.ts, line 1", actions.first())
    assertEquals(31, actions.size)
  }

  private fun copied() = compose.activity.getSystemService(ClipboardManager::class.java).primaryClip?.getItemAt(0)?.text.toString()

  private fun workspace() = core.threads.value.rows.first().ref.let { Workspace(it.environmentId, it.threadId, ROOT) }

  private fun show(path: String, line: Int? = null) {
    val route = Route.File("f", workspace(), path, "demo", line)
    compose.setContent { FastThemeProvider { FileScreen(core, route, onThread = {}, onMoved = {}, onBack = {}) } }
  }

  private fun openFile(name: String) {
    compose.onNode(hasScrollToNodeAction()).performScrollToNode(hasText(name))
    tap(name)
  }

  private fun openFiles() {
    core = pairedCore()
    launches.value = LaunchRequest(1, thread = core.threads.value.rows.first().ref)
    val pairings = Pairings(core, scope)
    compose.setContent { FastThemeProvider { FastAppRoot(core, pairings, Shares(core, { null }, scope), mutableIntStateOf(0), launches) } }
    browse()
  }

  /** Until the host said where the thread works, Files only says so. */
  private fun browse() {
    waitFor("Thread actions", description = true)
    runBlocking { withTimeout(WAIT_MS) { core.folderOf(launches.value.thread!!).first { it?.isConfirmed == true } } }
    compose.onNode(hasContentDescription("Thread actions")).performClick()
    tap("Files")
    waitFor("Refresh", description = true)
    waitFor("src")
  }

  private fun settle() {
    compose.onNode(hasContentDescription("Thread actions")).performClick()
    tap("Settle")
  }

  @Test
  fun settlingAThreadGoesToTheListPastItsFilesHoweverItWasOpened() {
    openFiles()
    back()
    waitFor("Thread actions", description = true)
    settle()
    waitFor("New thread", description = true)
    tap("Undo")
    compose.waitUntil(WAIT_MS) { core.actions.value.let { it.actions.isEmpty() && it.done == null } }

    val ref = launches.value.thread!!
    launches.value = LaunchRequest(2, thread = ref)
    browse()
    openFile("package.json")
    page("\"demo\"")
    launches.value = LaunchRequest(3, thread = ref)
    waitFor("Thread actions", description = true)
    settle()
    waitFor("New thread", description = true)
  }

  @Test
  fun filesStayOpenWhenTheirThreadIsArchivedElsewhereAndLeadBackToIt() {
    openFiles()
    openFile("package.json")
    page("\"demo\"")
    val ref = launches.value.thread!!
    world.elsewhere(ref.threadId.value, "thread.archive")
    compose.waitUntil(WAIT_MS) { core.threads.value.rows.none { it.ref == ref } }
    compose.waitForIdle()
    page("\"demo\"")
    back()
    waitFor("package.json")
    back()
    waitFor("Thread actions", description = true)
    back()
    waitFor("New thread", description = true)
  }

  @Test
  fun aSubagentsMenuHoldsItsFilesAndNothingElse() {
    core = pairedCore()
    val (parent, child) = core.threads.value.rows.map { it.ref }
    world.nest(child.threadId.value, parent.threadId.value)
    launches.value = LaunchRequest(1, thread = child)
    compose.setContent { FastThemeProvider { FastAppRoot(core, Pairings(core, scope), Shares(core, { null }, scope), mutableIntStateOf(0), launches) } }
    compose.waitUntil(WAIT_MS) { core.threads.value.rows.none { it.ref == child } }
    waitFor("Thread actions", description = true)
    compose.waitForIdle()
    compose.onNode(hasContentDescription("Thread actions")).performClick()
    waitFor("Files")
    assertEquals(listOf(false, false, false), listOf("Settle", "Rename", "Delete…").map { shows(it) })
    tap("Files")
    waitFor("Refresh", description = true)
  }

  private fun pairedCore(): T3Core {
    val dir = File(compose.activity.filesDir, "files").apply { deleteRecursively() }
    val core = T3Core(corePlatform(dir, InMemoryVault(), host, host, scope, { "test" }, elapsedMs = { SystemClock.elapsedRealtime() + aheadMs }, blobs = FileBlobs({ world.attachments.transport }, File(dir, "images"), File(dir, "image-cache"))))
    core.startInFront()
    core.pairNow(world)
    runBlocking { withTimeout(WAIT_MS) { core.threads.first { it.rows.isNotEmpty() } } }
    return core
  }

  private fun page(text: String): SemanticsNodeInteraction {
    waitFor(text, substring = true)
    return compose.onAllNodes(hasText(text, substring = true))[0]
  }

  private fun painter() = SourcePainter(LightTheme, compose.density)

  private fun rowHeight() = painter().rowHeight.toFloat()

  private fun TouchInjectionScope.tapRow(row: Int) {
    down(Offset(width / 2f, rowHeight() * (row + 0.5f)))
    up()
  }

  /** The middle of a cell in the code of a file of one to ninety-nine lines. */
  private fun TouchInjectionScope.at(row: Int, cell: Int) = Offset(26 * density + (2 + cell + 0.5f) * painter().cell, rowHeight() * (row + 0.5f))

  private fun tap(text: String) = compose.onAllNodes(hasText(text))[0].performClick()

  private fun back() = compose.activityRule.scenario.onActivity { it.onBackPressedDispatcher.onBackPressed() }

  private fun waitFor(text: String, substring: Boolean = false, description: Boolean = false) =
    compose.waitUntil(WAIT_MS) { if (description) compose.onAllNodes(hasContentDescription(text)).fetchSemanticsNodes().isNotEmpty() else shows(text, substring) }

  private fun shows(text: String, substring: Boolean = false) = compose.onAllNodes(hasText(text, substring = substring)).fetchSemanticsNodes().isNotEmpty()

  private companion object {
    const val WAIT_MS = 15_000L
    const val ROOT = "/work/project-app"

    /** Far above what drawing one screen takes and far below what one pass over every match on a long line does. */
    const val SLOW_DRAW_MS = 60.0
  }
}
