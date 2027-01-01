package dev.deepu.fast.app.diagnostics

import dev.deepu.fast.core.actions.ActionFailure
import dev.deepu.fast.core.auth.PairFailure
import dev.deepu.fast.core.runtime.LinkStatus
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class DiagnosticExportTest {
  @get:Rule val folder = TemporaryFolder()

  private val privateData = listOf(
    "192.168.10.17", "2001:db8:0:1::42", "[fe80::a%wlan0]:3773", "workstation", "build.local",
    "https://desk.private.ts.net:3773/pair#token=abcd", "person@example.com",
    "Bearer abc123", "ghp_abc123", "eyJhbGciOi.abc.123", "secret12345",
    "/home/alex/project", """C:\Users\me\secret""", "please fix the order form", "0.1.16\nChat: hello",
  )

  @Test
  fun arbitraryDeviceAndServerFieldsNeverEnterTheReport() {
    for (secret in privateData) {
      val report = DiagnosticExport.render(secret, 34, listOf(LinkStatus.Online to secret), emptyList(), emptyList(), null, null, "Terce Code")
      assertFalse(report, report.contains(secret))
      assertTrue(report, report.contains("model withheld"))
      assertTrue(report, report.contains("T3 Code unknown"))
    }
  }

  @Test
  fun keepsUsefulStructuredFieldsAndBoundsTheErrorHistory() {
    val report = DiagnosticExport.render(
      "Pixel 9 Pro", 35, listOf(LinkStatus.Online to "0.1.16", LinkStatus.Offline to null),
      listOf(ActionFailure.NotSaved), List(9) { PairFailure.CodeRejected }, 26, 154, "Terce Code",
    )
    for (expected in listOf("Terce Code ", "debug", "API 35", "Pixel 9 Pro", "connected", "offline", "0.1.16", "ACTION_NOTSAVED", "26 ms", "154 ms")) {
      assertTrue(report, expected in report)
    }
    assertEquals(5, Regex("PAIR_CODEREJECTED").findAll(report).count())
  }

  @Test
  fun onlyTheLatestCrashSurvivesWithoutMessagesPathsOrInjectedFrames() {
    val file = CrashFile(folder.newFile())
    assertNull(file.read())
    file.save(IllegalStateException("old"))
    val error = IllegalArgumentException(privateData.joinToString(), SecurityException("secret"))
    error.stackTrace = privateData.map { StackTraceElement(it, it, it, 42) }.toTypedArray()
    file.save(error)
    val trace = checkNotNull(file.read())
    assertFalse(trace.contains("Illegal state"))
    assertTrue(trace.contains("Invalid argument"))
    assertTrue(trace.contains("Permission denied"))
    assertTrue(trace.contains("#42"))
    for (secret in privateData) assertFalse(trace, trace.contains(secret))
    file.delete()
    assertNull(file.read())
  }

  @Test
  fun acknowledgingOneGenerationDoesNotHideAnIdenticalNewCrash() {
    val target = folder.newFile()
    target.writeText("Illegal state\n")
    val crash = CrashFile(target)
    crash.acknowledge(checkNotNull(crash.pending()))
    assertNull(CrashFile(target).pending())
    val error = IllegalStateException()
    crash.save(error)
    val first = checkNotNull(crash.pending())
    crash.acknowledge(first)
    assertNull(CrashFile(target).pending())
    assertEquals(first.trace, crash.read())
    crash.save(error)
    val second = checkNotNull(CrashFile(target).pending())
    assertEquals(first.trace, second.trace)
    assertNotEquals(first.generation, second.generation)
    crash.delete()
    assertTrue(folder.root.listFiles()!!.isEmpty())
  }

  @Test
  fun captureWithoutAPreviousHandlerBoundsAndReplacesTheReportAtomically() {
    val target = folder.newFile()
    val crash = CrashFile(target)
    crash.save(IllegalStateException())
    val previous = java.io.File(folder.root, "previous")
    java.nio.file.Files.createLink(previous.toPath(), target.toPath())
    val error = OutOfMemoryError("private message")
    val frame = StackTraceElement("dev.deepu.fast.MissingClass", "render", "private path", 42)
    val longFrame = StackTraceElement("dev.deepu.fast." + "A".repeat(120), "m".repeat(120), null, 3)
    error.initCause(IllegalArgumentException().apply { stackTrace = Array(48) { longFrame } })
    error.stackTrace = arrayOf(frame, StackTraceElement("dev.deepu.fast.Screen", "person@example.com", null, 1)) + Array(46) { longFrame }
    CrashCapture(crash::save, null).uncaughtException(Thread.currentThread(), error)
    assertTrue(previous.readText().startsWith("Illegal state"))
    assertTrue(target.length() in 1L..CrashFile.MAX_BYTES.toLong())
    val trace = checkNotNull(crash.read())
    assertTrue(trace.startsWith("Out of memory"))
    assertTrue("MissingClass::render #42" in trace)
    assertFalse("private" in trace || "person@example.com" in trace)
    assertEquals(2, folder.root.listFiles()!!.size)
  }

  @Test
  fun writesOffTheCrashingThreadAndAlwaysChainsToAndroid() {
    val caller = Thread.currentThread()
    val failure = IllegalStateException()
    var writer: Thread? = null
    var chained = false
    val capture = CrashCapture({
      writer = Thread.currentThread()
      throw java.io.IOException()
    }) { thread, error ->
      assertSame(caller, thread)
      assertSame(failure, error)
      chained = true
    }
    capture.uncaughtException(caller, failure)
    assertNotNull(writer)
    assertNotSame(caller, writer)
    assertTrue(chained)
  }
}
