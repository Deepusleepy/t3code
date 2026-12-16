package dev.deepu.fast.core.engine

import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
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

        override fun turnEnded(inPlace: Boolean) {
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
  fun aBusyOwnerHandsOffAfterATurnSoASiblingRunsOnOneThread() = runTest {
    val dispatcher = StandardTestDispatcher(testScheduler)
    val order = ArrayList<String>()
    val busy = Recorded(backgroundScope + dispatcher) { message -> order += "a:$message" }
    val sibling = Recorded(backgroundScope + dispatcher) { message -> order += "b:$message" }
    repeat(100) { busy.box.post(it.toString()) }
    sibling.box.post("now")
    runCurrent()
    val siblingAt = order.indexOf("b:now")
    assertTrue(siblingAt in 1 until 100, "sibling waited for the whole burst (index $siblingAt)")
    assertEquals(101, order.size)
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
  fun aThrowIsReportedAndAnswersOnlyTheMessageThatThrewAndTheNextIsHandled() = runTest {
    val owner = Recorded(backgroundScope + StandardTestDispatcher(testScheduler)) { message -> if (message == "bad") error("broken") }
    owner.box.post("bad")
    owner.box.post("good")
    runCurrent()
    assertEquals(listOf("bad", "good"), owner.handled)
    assertEquals(listOf("broken"), owner.errors.map { it.message })
    assertEquals(listOf<Pair<String, String?>>("bad" to "broken"), owner.unanswered)
  }

  @Test
  fun anErrorPostedOrDeliveredInPlaceAnswersOnlyThatMessageAndNeverEscapesTheScope() = runTest {
    val uncaught = ArrayList<Throwable>()
    val scope = CoroutineScope(SupervisorJob() + StandardTestDispatcher(testScheduler) + CoroutineExceptionHandler { _, failure -> uncaught += failure })
    val owner = Recorded(scope) { message -> if (message != "good") throw StackOverflowError(message) }
    owner.box.post("posted")
    owner.box.post("good")
    runCurrent()
    val reader = runCatching { owner.box.deliverOffMain("delivered") }
    owner.box.post("good")
    runCurrent()
    scope.cancel()
    assertEquals(listOf("posted", "good", "delivered", "good"), owner.handled)
    assertEquals(listOf("posted", "delivered"), owner.errors.map { it.message })
    assertEquals(listOf<Pair<String, String?>>("posted" to "posted", "delivered" to "delivered"), owner.unanswered)
    assertTrue(reader.isSuccess, "the error reached the thread that delivered the message")
    assertEquals(emptyList(), uncaught)
  }

  @Test
  fun noMessageIsHandledAfterTheScopeIsCancelledAndEveryOneLeftIsAnswered() = runTest {
    val scope = CoroutineScope(Job() + StandardTestDispatcher(testScheduler))
    val owner = Recorded(scope) { message -> if (message == "last") scope.cancel() }
    owner.box.post("last")
    owner.box.post("after")
    owner.box.post("later")
    runCurrent()
    assertEquals(listOf("last"), owner.handled)
    assertEquals(listOf<Pair<String, String?>>("after" to null, "later" to null), owner.unanswered)
    assertFalse(owner.box.post("late"))
  }

  @Test
  fun everyMessagePostedWhileTheScopeIsCancelledUnderADeliveryInPlaceIsHandledOrAnsweredExactlyOnce() {
    repeat(150) {
      val scope = CoroutineScope(Job() + Dispatchers.Default)
      val insideTheFirst = CountDownLatch(1)
      val mayGoOn = CountDownLatch(1)
      val accounted = CountDownLatch(41)
      val seen = ConcurrentLinkedQueue<Int>()
      val box =
        object : Mailbox<Int>(scope, { throw it }) {
          override fun handle(message: Int) {
            if (message == 0) {
              insideTheFirst.countDown()
              check(mayGoOn.await(5, TimeUnit.SECONDS))
            }
            seen += message
            accounted.countDown()
          }

          override fun undelivered(message: Int, cause: Throwable?) {
            seen += message
            accounted.countDown()
          }
        }
      val reader = thread { box.deliverOffMain(0) }
      assertTrue(insideTheFirst.await(5, TimeUnit.SECONDS))
      val poster = thread { for (message in 1..40) box.post(message) }
      scope.cancel()
      mayGoOn.countDown()
      reader.join()
      poster.join()
      assertTrue(accounted.await(5, TimeUnit.SECONDS), "${accounted.count} messages were neither handled nor answered")
      assertEquals((0..40).toList(), seen.sorted())
    }
  }
}
