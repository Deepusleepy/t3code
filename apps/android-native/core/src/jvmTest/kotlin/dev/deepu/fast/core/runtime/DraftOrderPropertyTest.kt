package dev.deepu.fast.core.runtime

import dev.deepu.fast.core.EnvironmentId
import dev.deepu.fast.core.Owner
import dev.deepu.fast.core.ThreadId
import dev.deepu.fast.core.ThreadRef
import dev.deepu.fast.core.engine.IntentResult
import dev.deepu.fast.core.engine.ThreadIntent
import dev.deepu.fast.core.outbox.CommandWire
import dev.deepu.fast.core.outbox.MessageCommand
import dev.deepu.fast.core.outbox.OperationKind
import dev.deepu.fast.core.outbox.SendMode
import dev.deepu.fast.core.outbox.SubmitResult
import dev.deepu.fast.core.persist.CountingDriver
import dev.deepu.fast.core.persist.GrantLease
import dev.deepu.fast.core.persist.NewSubmission
import dev.deepu.fast.core.persist.OperationId
import dev.deepu.fast.core.persist.TempStorage
import dev.deepu.fast.core.persist.UserStore
import dev.deepu.fast.core.persist.held
import dev.deepu.fast.core.persist.pair
import dev.deepu.fast.core.present.Refusal
import kotlin.coroutines.CoroutineContext
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.fail
import kotlin.time.Duration.Companion.minutes
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Runnable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest

/**
 * Drives one draft slot through generated schedules of editors, the held draft read, held submits
 * and saves, and checks every claim, commit, save and cold reopen against an independent record of
 * what the user authored, in authoring order.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class DraftOrderPropertyTest {
  @Test
  fun everyScheduleKeepsWhatWasAuthoredOnceAndInAuthoringOrder() = property { lab ->
    val failures = ArrayList<String>()
    for (seed in 0 until SCHEDULES) {
      val (trace, failure) = lab.generate(Random(seed))
      if (failure == null) continue
      val minimal = lab.shrink(trace)
      failures += "seed $seed: ${lab.run(minimal)}\n${minimal.render()}"
      if (failures.size == 3) break
    }
    if (failures.isNotEmpty()) fail("${failures.size} failing schedules, minimal traces:\n\n${failures.joinToString("\n\n")}")
  }

  @Test
  fun aStoredDraftClaimedWhileAnEarlierSendIsOutstandingStaysInFrontOfItWhenItFails() = trace(
    Schedule(disk = true, listOf(Open(), Initial(0), Collect(0), Type(0), Send(0), Store(), Collect(0), Commit(Outcome.Fail), Callback, Collect(0))),
  )

  @Test
  fun aSendThatFailsWhileALaterOneIsOutstandingStaysInFrontOfIt() = trace(
    Schedule(disk = false, listOf(Open(), Initial(0), Collect(0), Store(), Type(0), Send(0), Type(0), Send(0), Commit(Outcome.Fail), Callback, Collect(0), Commit(Outcome.Fail), Callback, Collect(0))),
  )

  @Test
  fun aRemainderCommittedAfterAClaimKeepsTheStoredDraftFirst() = trace(
    Schedule(disk = true, listOf(Open(), Initial(0), Collect(0), Type(0), Send(0), Type(0), Send(0), Type(0), Send(0), Store(), Collect(0), Commit(Outcome.Ok), Callback, Commit(Outcome.Ok))),
  )

  @Test
  fun aReopenWhileASendTappedBeforeTheLoadIsOutstandingKeepsTheStoredDraftFirst() = trace(
    Schedule(disk = true, listOf(Open(), Initial(0), Collect(0), Type(0), Send(0), Type(0), Store(), Leave(0), Open(), Initial(1), Collect(1), Commit(Outcome.Fail), Callback, Collect(1))),
  )

  @Test
  fun aPassiveWarmAfterASendAndAFailedReadKeepsTheSendInFrontOfLaterTyping() = trace(
    Schedule(disk = true, listOf(Open(), Initial(0), Collect(0), Type(0), Send(0), Type(0), Leave(0), Probe, Store(fail = true), ProbeClose, Open(), Initial(2), Collect(2), HostChanged, Store(), Collect(2))),
  )

  @Test
  fun aSendThatFailsAfterARefusedSaveIsSavedWhileTheEditorStaysOpen() = trace(
    Schedule(disk = false, listOf(Open(), Initial(0), Collect(0), Store(), Type(0), Tick, Store(fail = true), Send(0), Commit(Outcome.Fail), Callback, Collect(0))),
  )

  @Test
  fun aReopenBeforeTheStoredDraftIsReadKeepsWhatWasTyped() = trace(
    Schedule(disk = true, listOf(Open(), Initial(0), Collect(0), Type(0), Leave(0), Open(), Initial(1), Collect(1), Store(), Collect(1))),
    Schedule(disk = true, listOf(Open(), Initial(0), Collect(0), Type(0), Leave(0), Open(editFirst = false), Collect(1), Initial(1), Store(), Collect(1))),
    Schedule(disk = true, listOf(Open(), Initial(0), Collect(0), Type(0), Send(0), Store(fail = true), Collect(0), Leave(0), Open(), Initial(1), Collect(1), HostChanged, Store(), Collect(1))),
  )

  @Test
  fun aSecondBindOnALiveEditorTakesItsTextOnceInEitherCollectorOrder() = trace(
    Schedule(disk = false, listOf(Open(), Initial(0), Collect(0), Store(), Type(0), Open(), Collect(0), Initial(1), Collect(1), Type(0), Leave(0))),
    Schedule(disk = false, listOf(Open(), Initial(0), Collect(0), Store(), Type(0), Open(editFirst = false), Collect(1), Initial(1), Collect(0), Type(0), Send(0), Leave(0))),
    Schedule(disk = false, listOf(Open(), Initial(0), Collect(0), Store(), Type(0), Probe, Collect(0), ProbeClose, Open(), Initial(2), Collect(2))),
  )

  @Test
  fun aSubmittedOrDuplicateSendWakesTheEditorForTheTextItHeldBack() = trace(
    Schedule(disk = false, listOf(Open(), Initial(0), Collect(0), Store(), Type(0), Send(0), Type(0), Send(0), Commit(Outcome.Fail), Callback, Collect(0), Commit(Outcome.Ok), Callback)),
    Schedule(disk = false, listOf(Open(), Initial(0), Collect(0), Store(), Type(0), Send(0), Type(0), Send(0), Commit(Outcome.Fail), Callback, Collect(0), Commit(Outcome.Duplicate), Callback)),
    Schedule(disk = true, listOf(Open(), Initial(0), Collect(0), Type(0), Send(0), Store(), Collect(0), Commit(Outcome.Ok), Callback)),
  )

  private fun trace(vararg schedules: Schedule) = property { lab ->
    val failures = schedules.mapNotNull { schedule -> lab.run(schedule, strict = true)?.let { "$it\n${schedule.render()}" } }
    if (failures.isNotEmpty()) fail(failures.joinToString("\n\n"))
  }

  private fun property(body: suspend TestScope.(Lab) -> Unit) = runTest(timeout = 5.minutes) {
    val lab = Lab(this)
    lab.open()
    try {
      body(lab)
    } finally {
      lab.close()
    }
  }

  private companion object {
    const val SCHEDULES = 2000
    const val MAX_STEPS = 36
    const val SAVE_DELAY_MS = 400L
  }

  enum class Outcome { Ok, Duplicate, Fail }

  sealed interface Step

  data class Open(val editFirst: Boolean = true) : Step

  data object Probe : Step

  data object ProbeClose : Step

  data class Initial(val editor: Int) : Step

  data class Collect(val editor: Int) : Step

  data class Type(val editor: Int, val same: Boolean = false) : Step

  data class Clear(val editor: Int) : Step

  data class Send(val editor: Int) : Step

  data class Leave(val editor: Int) : Step

  data class Store(val fail: Boolean = false) : Step

  data class Commit(val outcome: Outcome) : Step

  data object Callback : Step

  data object Tick : Step

  data object Flush : Step

  data object HostChanged : Step

  data class Schedule(val disk: Boolean, val steps: List<Step>) {
    fun render() = (listOf("disk holds D: $disk") + steps.mapIndexed { i, step -> "  ${i + 1}. $step" }).joinToString("\n")
  }

  private class Violation(message: String) : Exception(message)

  /** What the draft was, and how many changes had been made, when a store call of the slot queued. */
  private class Queued(val text: String, val edits: Int)

  /** Store calls of the slot under test wait here until the schedule runs them. */
  private class Gate(private val inner: CoroutineDispatcher) : CoroutineDispatcher() {
    private val queued = ArrayList<Pair<CoroutineContext, Runnable>>()
    var holding = false

    val busy: Boolean
      get() = queued.isNotEmpty()

    override fun dispatch(context: CoroutineContext, block: Runnable) {
      if (holding) queued += context to block else inner.dispatch(context, block)
    }

    fun step() {
      val tasks = queued.toList()
      queued.clear()
      for ((context, block) in tasks) inner.dispatch(context, block)
    }
  }

  private class Token(val id: Int, val text: String) {
    var where = Where.Disk
    var send = -1
  }

  private enum class Where { Disk, Field, Waiting, Out, Gone }

  private class Editor(val index: Int, val bound: Bound, val probe: Boolean, editFirst: Boolean) {
    val field = ArrayList<Token>()
    val startup = ArrayDeque<Boolean>(if (probe) emptyList() else if (editFirst) listOf(true, false) else listOf(false, true))
    var seen = -1
    var live = true
  }

  private class Bound(val slot: DraftSlot, val id: Long) {
    fun edit(text: String) = slot.edit(id, text)

    fun claim(field: String) = slot.claim(id, field)

    fun reserve(operation: OperationId, text: String, parked: ParkedSubmit) = slot.reserve(id, operation, text, parked)

    fun unbind() = slot.unbind()

    val wakes: Int
      get() = slot.unclaimed.value
  }

  private fun Drafts.bound(ref: ThreadRef): Bound? = bind(ref)?.let { Bound(it.slot, it.id) }

  private class SendRecord(val index: Int, val operation: OperationId, val tokens: List<Token>) {
    var answer: CompletableDeferred<IntentResult>? = null
    var intent: ThreadIntent.Send? = null
    var remainder: String? = null
    var outcome: Outcome? = null
    var submitted: SubmitResult? = null
    var called = false
  }

  private inner class Lab(private val test: TestScope) {
    private val env = EnvironmentId("e1")
    private val temp = TempStorage(preMigrated = true)
    private val driver = CountingDriver(fastSync = true)
    private val gate = Gate(StandardTestDispatcher(test.testScheduler))
    private lateinit var user: UserStore
    private lateinit var probe: UserStore
    private lateinit var grant: GrantLease
    private var threads = 0

    suspend fun open() {
      val storage = temp.open(test.backgroundScope, StandardTestDispatcher(test.testScheduler))
      val owner = storage.pair("e1").owner
      storage.close()
      grant = held(Owner(env, owner.gen))
      user = UserStore.open(driver, temp.paths.user, gate).first
      probe = runBlocking(Dispatchers.IO) { UserStore.open(CountingDriver(fastSync = true), temp.paths.user, Dispatchers.IO).first }
    }

    suspend fun close() {
      gate.holding = false
      try {
        user.close()
      } finally {
        runBlocking(Dispatchers.IO) { probe.close() }
        temp.dir.deleteRecursively()
      }
    }

    fun generate(random: Random): Pair<Schedule, String?> {
      val steps = ArrayList<Step>()
      val run = Run(random.nextBoolean())
      val failure =
        try {
          run.begin()
          while (steps.size < MAX_STEPS) {
            val step = run.choose(random) ?: break
            steps += step
            run.apply(step)
          }
          run.finish()
          null
        } catch (violation: Violation) {
          violation.message
        } finally {
          run.end()
        }
      return Schedule(run.disk, steps) to failure
    }

    fun run(schedule: Schedule, strict: Boolean = false): String? {
      val run = Run(schedule.disk)
      return try {
        run.begin()
        for ((index, step) in schedule.steps.withIndex()) {
          if (run.enabled(step)) run.apply(step) else if (strict && step !is Collect) return "step ${index + 1}, $step, could not run"
        }
        run.finish()
        null
      } catch (violation: Violation) {
        violation.message
      } finally {
        run.end()
      }
    }

    fun shrink(schedule: Schedule): Schedule {
      var best = schedule
      var chunk = best.steps.size / 2
      while (chunk >= 1) {
        var start = 0
        var removed = false
        while (start < best.steps.size) {
          val candidate = best.copy(steps = best.steps.take(start) + best.steps.drop(start + chunk))
          if (run(candidate) != null) {
            best = candidate
            removed = true
          } else start += chunk
        }
        if (!removed) chunk /= 2
      }
      if (best.disk && run(best.copy(disk = false)) != null) best = best.copy(disk = false)
      return best
    }

    private inner class Run(val disk: Boolean) {
      private val ref = ThreadRef(env, ThreadId("t-${++threads}"))
      private val crashes = ArrayList<Throwable>()
      private val reported = ArrayList<Throwable>()
      private val scope = CoroutineScope(test.backgroundScope.coroutineContext + SupervisorJob() + gateFree + CoroutineExceptionHandler { _, failure -> crashes += failure })
      private val drafts = Drafts(user, scope, SAVE_DELAY_MS, { grant }, reported::add)
      private val tokens = ArrayList<Token>()
      private val editors = ArrayList<Editor>()
      private val sends = ArrayList<SendRecord>()
      private val unsent = ArrayList<OperationId>()
      private var queued: Queued? = null
      private var edits = 0
      private var refused = false
      private var slot: DraftSlot? = null
      private var owner = -1
      private var changedSinceWrite = false
      private var changedSinceStore = false
      private var changedSinceRelease = false
      private var readFailed = false
      private val gateFree: CoroutineContext
        get() = StandardTestDispatcher(test.testScheduler)

      fun begin() {
        if (disk) {
          tokens += Token(0, "D")
          check(runBlocking(Dispatchers.IO) { probe.saveDraft(grant, ref.threadId, 1, "D") })
        }
        drafts.open(env)
        gate.holding = true
      }

      fun end() {
        scope.cancel()
        driver.failStatement = null
        gate.holding = false
        gate.step()
        test.runCurrent()
      }

      private fun settle() {
        test.runCurrent()
        if (crashes.isNotEmpty()) violate("the slot crashed: ${crashes.first()}")
        if (gate.busy && queued == null) queued = Queued(durable(), edits)
      }

      private fun violate(message: String): Nothing = throw Violation(message)

      private fun survivors() = tokens.filter { it.where != Where.Gone }

      private fun join(list: List<Token>) = list.map { it.text }.filter { it.isNotBlank() }.joinToString("\n\n")

      private fun durable() = join(survivors())

      private fun claimable(): List<Token> {
        val alive = survivors()
        val lastOut = alive.indexOfLast { it.where == Where.Out }
        return alive.drop(lastOut + 1).filter { it.where != Where.Disk }
      }

      private fun live(editor: Int) = editors.getOrNull(editor)?.takeIf { it.live && !it.probe }

      private val released: SendRecord?
        get() = sends.firstOrNull { it.intent != null && it.outcome == null }

      private val answerable: SendRecord?
        get() = sends.firstOrNull { it.outcome != null && !it.called }

      fun enabled(step: Step): Boolean =
        when (step) {
          is Open -> editors.size < 5 && editors.count { it.live && !it.probe } < 2
          Probe -> editors.size < 5 && editors.none { it.live && it.probe }
          ProbeClose -> editors.any { it.live && it.probe }
          is Initial -> live(step.editor)?.startup?.firstOrNull() == true
          is Collect -> live(step.editor)?.let { it.startup.firstOrNull() == false || (it.startup.isEmpty() && it.seen != it.bound.wakes) } == true
          is Type -> live(step.editor)?.startup?.isEmpty() == true
          is Clear -> live(step.editor)?.let { it.startup.isEmpty() && it.field.isNotEmpty() } == true
          is Send -> live(step.editor)?.let { it.startup.isEmpty() && join(it.field).isNotBlank() } == true
          is Leave -> live(step.editor) != null
          is Store -> gate.busy
          is Commit -> released?.intent != null && released?.outcome == null
          Callback -> answerable != null
          Tick, Flush, HostChanged -> true
        }

      fun choose(random: Random): Step? {
        val options = ArrayList<Pair<Double, Step>>()
        fun offer(weight: Double, step: Step) {
          if (enabled(step)) options += weight to step
        }
        offer(1.2, Open(random.nextBoolean()))
        offer(0.4, Probe)
        offer(0.8, ProbeClose)
        for (editor in editors.indices) {
          offer(3.0, Initial(editor))
          offer(3.0, Collect(editor))
          offer(3.0, Type(editor, random.nextInt(5) == 0))
          offer(0.3, Clear(editor))
          offer(2.5, Send(editor))
          offer(0.7, Leave(editor))
        }
        offer(3.0, Store(random.nextInt(4) == 0))
        offer(3.0, Commit(listOf(Outcome.Ok, Outcome.Ok, Outcome.Duplicate, Outcome.Fail, Outcome.Fail)[random.nextInt(5)]))
        offer(3.0, Callback)
        offer(0.8, Tick)
        offer(0.4, Flush)
        offer(0.4, HostChanged)
        if (options.isEmpty()) return null
        var pick = random.nextDouble(options.sumOf { it.first })
        for ((weight, step) in options) {
          pick -= weight
          if (pick < 0) return step
        }
        return options.last().second
      }

      fun apply(step: Step) {
        when (step) {
          is Open -> open(step.editFirst, probe = false)
          Probe -> open(editFirst = true, probe = true)
          ProbeClose -> editors.first { it.live && it.probe }.let { it.live = false; it.bound.unbind() }
          is Initial -> editors[step.editor].let { it.startup.removeFirst(); it.bound.edit(join(it.field)) }
          is Collect -> collect(editors[step.editor])
          is Type -> type(editors[step.editor], step.same)
          is Clear -> clear(editors[step.editor])
          is Send -> send(editors[step.editor])
          is Leave -> editors[step.editor].let { it.live = false; it.bound.edit(join(it.field)); it.bound.unbind() }
          is Store -> store(step.fail)
          is Commit -> commit(checkNotNull(released), step.outcome)
          Callback -> callback(checkNotNull(answerable))
          Tick -> test.advanceTimeBy(SAVE_DELAY_MS + 1)
          Flush -> drafts.flushAll()
          HostChanged -> drafts.hostChanged(env)
        }
        settle()
        if (step == HostChanged && !gate.busy) readFailed = false
      }

      private fun changed() {
        unwritten()
        refused = false
      }

      private fun unwritten() {
        edits++
        changedSinceWrite = true
        changedSinceStore = true
        changedSinceRelease = true
      }

      private fun open(editFirst: Boolean, probe: Boolean) {
        for (token in tokens) if (token.where == Where.Field) token.where = Where.Waiting
        val bound = drafts.bound(ref) ?: violate("a bind on an open directory found no slot")
        if (bound.slot !== slot) {
          if (tokens.any { it.where == Where.Out }) violate("a new slot replaced one that still had a send outstanding")
          for (token in survivors()) token.where = Where.Disk
          slot = bound.slot
        }
        owner = editors.size
        editors += Editor(editors.size, bound, probe, editFirst)
      }

      private fun collect(editor: Editor) {
        if (editor.startup.firstOrNull() == false) editor.startup.removeFirst()
        editor.seen = editor.bound.wakes
        val claimed = editor.bound.claim(join(editor.field))
        if (editor.index != owner) {
          if (claimed != null) violate("editor ${editor.index}, replaced by a newer bind, claimed \"$claimed\"")
          return
        }
        val expected = claimable()
        if (claimed == null) {
          if (join(editor.field) != join(expected)) violate("editor ${editor.index}'s claim took nothing; its field \"${join(editor.field)}\" should be \"${join(expected)}\"")
          return
        }
        if (claimed != join(expected)) violate("editor ${editor.index} claimed \"$claimed\"; authoring order gives \"${join(expected)}\"")
        editor.field.clear()
        editor.field += expected
        for (token in expected) token.where = Where.Field
      }

      private fun type(editor: Editor, same: Boolean) {
        val token = Token(tokens.size, if (same) "same" else "t${tokens.size}")
        tokens += token
        token.where = if (editor.index == owner) Where.Field else Where.Gone
        if (editor.index == owner) changed()
        editor.field += token
        editor.bound.edit(join(editor.field))
      }

      private fun clear(editor: Editor) {
        if (editor.index == owner) {
          for (token in editor.field) token.where = Where.Gone
          changed()
        }
        editor.field.clear()
        editor.bound.edit("")
      }

      private fun send(editor: Editor) {
        val record = SendRecord(sends.size, OperationId("${ref.threadId.value}-op-${sends.size}"), editor.field.toList())
        val parked = ParkedSubmit("${record.operation.value}-m", SendMode.Auto, emptyList(), { operation, intent -> submitted(operation, intent) }, { operation, refusal -> if (refusal == Refusal.Storage) unsent += operation })
        val mine = editor.index == owner
        if (mine) for (token in record.tokens) {
          token.where = Where.Out
          token.send = record.index
        }
        val taken = editor.bound.reserve(record.operation, join(editor.field), parked)
        if (!mine) {
          if (taken) violate("editor ${editor.index}, replaced by a newer bind, sent \"${join(editor.field)}\"")
          return
        }
        if (!taken) violate("the newest editor's send of \"${join(editor.field)}\" was refused")
        sends += record
        editor.field.clear()
      }

      private fun submitted(operation: OperationId, intent: ThreadIntent): CompletableDeferred<IntentResult> {
        val record = sends.firstOrNull { it.operation == operation } ?: violate("a send that was never tapped was submitted: $operation")
        if (record.intent != null) violate("send ${record.index} was submitted twice")
        if (sends.any { it.intent != null && !it.called }) violate("send ${record.index} was submitted while an earlier one was unresolved")
        val send = intent as? ThreadIntent.Send ?: violate("send ${record.index} was submitted as $intent")
        if (send.text != join(record.tokens)) violate("send ${record.index} carried \"${send.text}\", the tap was \"${join(record.tokens)}\"")
        record.intent = send
        changedSinceRelease = false
        record.remainder = join(survivors().filter { it.where != Where.Out || it.send != record.index })
        return CompletableDeferred<IntentResult>().also { record.answer = it }
      }

      private fun store(fail: Boolean) {
        var failed: String? = null
        if (fail) driver.failStatement = { sql -> if ("drafts" in sql) IllegalStateException("disk says no").also { failed = sql } else null }
        val before = driver.stepped.size
        val changedBefore = changedSinceStore
        changedSinceStore = false
        val call = checkNotNull(queued)
        queued = null
        gate.step()
        test.runCurrent()
        driver.failStatement = null
        val ran = driver.stepped.drop(before).map { it.second }
        val read = ran.any { it.trimStart().startsWith("SELECT") && "FROM drafts" in it } || failed?.trimStart()?.startsWith("SELECT") == true
        val wrote = ran.any { it.trimStart().startsWith("INSERT INTO drafts") }
        when {
          read && failed == null -> {
            readFailed = false
            for (token in tokens) if (token.where == Where.Disk) token.where = Where.Waiting
          }
          read -> {
            readFailed = true
            for (record in sends) if (record.intent == null && record.outcome == null && !record.called && record.tokens.any { it.where == Where.Out }) {
              if (record.operation !in unsent) violate("send ${record.index}, returned by a failed read, was not told why")
              for (token in record.tokens) token.where = Where.Waiting
              record.called = true
            }
          }
          failed != null -> {
            refused = edits == call.edits
            unwritten()
          }
          wrote -> saved(call, changedBefore)
        }
      }

      private fun saved(call: Queued, changedSinceItStarted: Boolean) {
        val now = runBlocking(Dispatchers.IO) { probe.draft(env, ref.threadId) }?.text.orEmpty()
        if (now != call.text) violate("a save wrote \"$now\"; the draft when it queued was \"${call.text}\"")
        if (!changedSinceWrite) violate("a save rewrote \"$now\" with nothing changed since the last write")
        changedSinceWrite = changedSinceItStarted
        refused = false
      }

      private fun commit(record: SendRecord, outcome: Outcome) {
        record.outcome = outcome
        if (outcome == Outcome.Fail) return
        val send = checkNotNull(record.intent)
        val result =
          runBlocking(Dispatchers.IO) {
            val commandId = "c-${record.operation.value}"
            val messageId = checkNotNull(send.messageId)
            val payload = CommandWire.message(MessageCommand(ref.threadId, send.text, send.attachments, send.mode), commandId, messageId)
            probe.submit(NewSubmission(record.operation, grant, ref.threadId, messageId, send.text, send.draftRevision, commandId, payload, 0, remainder = send.remainder))
          }
        if (result !is SubmitResult.Submitted) violate("send ${record.index}'s transaction answered $result")
        record.submitted = result
        val draft = runBlocking(Dispatchers.IO) { probe.draft(env, ref.threadId) }?.text.orEmpty()
        val outbox = runBlocking(Dispatchers.IO) { probe.operations(env) }.filter { it.thread == ref.threadId }.mapNotNull { (it.kind as? OperationKind.Message)?.text }
        if (outbox.lastOrNull() != join(record.tokens)) violate("send ${record.index}'s outbox row holds \"${outbox.lastOrNull()}\", the tap was \"${join(record.tokens)}\"")
        if (draft != record.remainder) violate("send ${record.index} committed the draft \"$draft\"; what remained at its release was \"${record.remainder}\"")
        changedSinceWrite = changedSinceRelease
      }

      private fun callback(record: SendRecord) {
        record.called = true
        val consumed = record.outcome != Outcome.Fail
        for (token in record.tokens) token.where = if (consumed) Where.Gone else Where.Waiting
        if (record.outcome == Outcome.Duplicate) changed()
        if (record.outcome == Outcome.Fail) refused = false
        val answer = checkNotNull(record.answer)
        when (record.outcome) {
          Outcome.Ok -> answer.complete(IntentResult.Sent(checkNotNull(record.submitted)))
          Outcome.Duplicate -> answer.complete(IntentResult.Sent(SubmitResult.Duplicate(record.operation)))
          else -> answer.completeExceptionally(IllegalStateException("the outbox insert failed"))
        }
      }

      fun finish() {
        drain()
        val newest = editors.getOrNull(owner)?.takeIf { it.live && !it.probe }
        if (newest != null && join(newest.field) != durable()) violate("after every send settled the newest field is \"${join(newest.field)}\"; authoring order gives \"${durable()}\"")
        repeat(2) {
          apply(Tick)
          drain()
        }
        val open = runBlocking(Dispatchers.IO) { probe.draft(env, ref.threadId) }?.text.orEmpty()
        if (!refused && open != durable()) violate("with every editor still open and no save refused since the last change, the stored draft is \"$open\"; authoring order gives \"${durable()}\"")
        for (editor in editors.filter { it.live }) apply(if (editor.probe) ProbeClose else Leave(editor.index))
        apply(Flush)
        drain()
        apply(Tick)
        drain()
        val draft = runBlocking(Dispatchers.IO) { probe.draft(env, ref.threadId) }?.text.orEmpty()
        if (draft != durable()) violate("the stored draft is \"$draft\"; authoring order gives \"${durable()}\"")
        val outbox = runBlocking(Dispatchers.IO) { probe.operations(env) }.filter { it.thread == ref.threadId }.mapNotNull { (it.kind as? OperationKind.Message)?.text }
        val consumed = sends.filter { it.outcome == Outcome.Ok || it.outcome == Outcome.Duplicate }.map { join(it.tokens) }
        if (outbox != consumed) violate("the outbox holds $outbox; the sends that went out were $consumed")
        reopen()
      }

      private fun drain() {
        repeat(400) {
          val step =
            editors.firstNotNullOfOrNull { editor -> listOf(Initial(editor.index), Collect(editor.index)).firstOrNull(::enabled) }
              ?: Commit(Outcome.Ok).takeIf(::enabled)
              ?: Callback.takeIf { enabled(it) }
              ?: Store().takeIf(::enabled)
              ?: HostChanged.takeIf { readFailed }
              ?: return
          apply(step)
        }
        violate("the slot never went quiet")
      }

      private fun reopen() {
        val expected = durable()
        val cold = Drafts(user, scope, SAVE_DELAY_MS, { grant }, reported::add)
        gate.holding = false
        cold.open(env)
        val writes = driver.stepped.size
        val bound = cold.bound(ref) ?: violate("a cold bind found no slot")
        bound.edit("")
        settle()
        val field = bound.claim("").orEmpty()
        bound.unbind()
        settle()
        test.advanceTimeBy(SAVE_DELAY_MS * 2)
        settle()
        if (field != expected) violate("a cold reopen shows \"$field\"; authoring order gives \"$expected\"")
        val rewrites = driver.stepped.drop(writes).map { it.second }.filter { it.trimStart().startsWith("INSERT INTO drafts") }
        if (rewrites.isNotEmpty()) violate("a cold reopen that changed nothing wrote the draft again")
      }
    }
  }
}
