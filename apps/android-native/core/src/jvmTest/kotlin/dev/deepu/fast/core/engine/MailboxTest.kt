package dev.deepu.fast.core.engine

import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.plus
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest

@kotlin.OptIn(ExperimentalCoroutinesApi::class)
class MailboxTest {
  private class Recorded(scope: CoroutineScope, private val onHandle: Recorded.(String) -> Unit = {}) {
    val handled = ArrayList<String>()
    val turns = ArrayList<Int>()
    val unanswered = ArrayList<Pair<String, String?>>()
    val errors = ArrayList<Throwable>()
    private var inTurn = 0

    val box =
      object : Mailbox<String>(scope, errors::add) {
        override fun handle(message: String) {
          handled += message
          inTurn++
          onHandle(message)
        }

        override fun turnEnded() {
          turns += inTurn
          inTurn = 0
        }

        override fun undelivered(message: String, cause: Throwable?) {
          synchronized(unanswered) { unanswered += message to cause?.message }
        }
      }
  }

  @Test
  fun aPostedMessageIsLeftToThePoolAndADeliveredOneIsHandledWhereItStands() = runTest {
    val owner = Recorded(backgroundScope + StandardTestDispatcher(testScheduler))
    assertTrue(owner.box.post("posted"))
    assertEquals(emptyList(), owner.handled)
    runCurrent()
    assertEquals(listOf("posted"), owner.handled)
    assertTrue(owner.box.deliverOffMain("delivered"))
    assertEquals(listOf("posted", "delivered"), owner.handled)
    assertEquals(listOf(1, 1), owner.turns)
  }

  @Test
  fun aMessageSentFromInsideATurnWaitsForThatTurnAndOnlyOneIsHandledInPlace() = runTest {
    lateinit var owner: Recorded
    owner =
      Recorded(backgroundScope + StandardTestDispatcher(testScheduler)) { message ->
        if (message == "first") {
          box.deliverOffMain("second")
          box.post("third")
          assertEquals(listOf("first"), owner.handled)
        }
      }
    owner.box.deliverOffMain("first")
    assertEquals(listOf("first"), owner.handled)
    runCurrent()
    assertEquals(listOf("first", "second", "third"), owner.handled)
    assertEquals(listOf(1, 2), owner.turns)
  }

  @Test
  fun messagesFromManyThreadsAreHandledOneAtATimeInEachSendersOrderAndNoneIsLost() {
    val senders = 8
    val each = 20_000
    val scope = CoroutineScope(Job() + Dispatchers.Default)
    val done = CountDownLatch(senders * each)
    val last = IntArray(senders) { -1 }
    var inside = false
    var overlaps = 0
    var disorder = 0
    val box =
      object : Mailbox<Long>(scope, { throw it }) {
        override fun handle(message: Long) {
          if (inside) overlaps++
          inside = true
          val sender = (message shr 32).toInt()
          val index = message.toInt()
          if (index != last[sender] + 1) disorder++
          last[sender] = index
          inside = false
          done.countDown()
        }
      }
    val threads =
      List(senders) { sender ->
        thread {
          for (index in 0 until each) {
            val message = (sender.toLong() shl 32) or index.toLong()
            if (sender % 2 == 0) box.deliverOffMain(message) else box.post(message)
          }
        }
      }
    threads.forEach { it.join() }
    assertTrue(done.await(30, TimeUnit.SECONDS), "${done.count} messages were never handled")
    scope.cancel()
    assertEquals(listOf(0, 0), listOf(overlaps, disorder))
    assertEquals(List(senders) { each - 1 }, last.toList())
  }

  @Test
  fun whatWaitsWhenTheOwnerStopsIsAnsweredAndSoIsEverythingSentLater() = runTest {
    lateinit var owner: Recorded
    owner = Recorded(backgroundScope + StandardTestDispatcher(testScheduler)) { message -> if (message == "stop") box.stop() }
    owner.box.post("before")
    owner.box.post("stop")
    owner.box.post("waiting")
    runCurrent()
    assertEquals(listOf("before", "stop"), owner.handled)
    assertFalse(owner.box.post("late"))
    assertFalse(owner.box.deliverOffMain("later"))
    assertEquals(listOf<Pair<String, String?>>("waiting" to null, "late" to null, "later" to null), owner.unanswered)
  }

  @Test
  fun aScopeThatEndsAnswersEveryMessageItNeverHandled() = runTest {
    val scope = CoroutineScope(Job() + StandardTestDispatcher(testScheduler))
    val owner = Recorded(scope)
    owner.box.post("queued")
    scope.cancel()
    runCurrent()
    assertFalse(owner.box.post("late"))
    assertEquals(listOf("queued", "late"), owner.handled + owner.unanswered.map { it.first })
    assertEquals(1, owner.handled.size + owner.unanswered.count { it.first == "queued" })
  }

  @Test
  fun aMessageWhoseHandlingThrowsIsReportedAndAnsweredAndTheOwnerGoesOn() = runTest {
    val owner = Recorded(backgroundScope + StandardTestDispatcher(testScheduler)) { message -> if (message == "bad") error("broken") }
    owner.box.post("bad")
    owner.box.post("good")
    runCurrent()
    assertEquals(listOf("bad", "good"), owner.handled)
    assertEquals(listOf("broken"), owner.errors.map { it.message })
    assertEquals(listOf<Pair<String, String?>>("bad" to "broken"), owner.unanswered)
  }
}
