package tserver.runtime.task

import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import tserver.api.io.CallbackTargetResult
import tserver.api.io.IoValue
import tserver.api.io.requireLong
import tserver.api.task.*
import tserver.runtime.io.IoScope
import tserver.runtime.io.PluginIoRuntime
import java.util.concurrent.atomic.AtomicReference
import java.util.logging.Logger
import java.util.logging.LogRecord

class PluginTaskRuntimeTest {
    private class Fixture(val maxRecords: Int = 256, val maxActive: Int = 64, val maxQueue: Int = 128, logger: Logger? = null) : AutoCloseable {
        var now = 0L
        var scope = IoScope("room", 1, 0)
        val io = PluginIoRuntime(nanoTime = { now })
        val owner = io.owner(false, { true }) { scope }
        val tasks: PluginTasks = if (maxRecords == 256 && maxActive == 64 && maxQueue == 128 && logger == null) owner.taskService
            else PluginTaskRuntime(owner, { now }, maxRecords, maxActive, maxQueue, logger = logger ?: Logger.getLogger("task-test"))
        val target = (owner.targets.currentMatch() as CallbackTargetResult.Captured).target
        fun tick(times: Int = 1) { repeat(times) { now += 100_000_000L; io.drain(maxCallbacks = 32, maxNanos = Long.MAX_VALUE) } }
        fun define(id: String = "test", reducer: TaskReducer = TaskReducer { TaskDecision.Stay(it.state) },
                   effects: TaskEffectHandler? = null) {
            assertTrue(tasks.register(TaskDefinition(id, reducer, effects = effects)) is TaskRegistration.Registered)
        }
        fun start(id: String = "test", key: String = "root", input: IoValue = IoValue.Null): TaskRef =
            (tasks.start(key, target, TaskSpec(id, input)) as TaskStart.Accepted).task
        fun snapshot(ref: TaskRef) = (tasks.snapshot(ref) as TaskLookup.Found).snapshot
        override fun close() { owner.close(); (tasks as? AutoCloseable)?.close(); io.close(); assertTrue(io.awaitTermination(1000)) }
    }

    @Test fun startsAreDeferredAndPresetsUseSameRuntime() = Fixture().use { f ->
        var calls = 0
        f.define(reducer = TaskReducer { calls++; TaskDecision.Finish(TaskResult(TaskResultKind.SUCCESS, it.input)) })
        assertTrue(f.tasks.registerPreset(TaskPreset("default", TaskSpec("test", IoValue.Text("default")))) is TaskRegistration.Registered)
        val ref = (f.tasks.startPreset("root", f.target, "default", IoValue.Text("override")) as TaskStart.Accepted).task
        assertEquals(0, calls)
        f.tick()
        assertEquals(1, calls)
        assertEquals(TaskStatus.FINISHED, f.snapshot(ref).status)
        assertEquals(IoValue.Text("override"), f.snapshot(ref).result?.value)
    }

    @Test fun taskPumpAdvancesBehindTwoContinuouslyDueTimers() = Fixture().use { f ->
        var periodicCalls = 0
        repeat(2) {
            assertTrue(f.owner.scheduler.every(f.target, 100) { periodicCalls++ } is tserver.api.schedule.ScheduleSubmission.Accepted)
        }
        f.define(reducer = TaskReducer { TaskDecision.Finish(TaskResult(TaskResultKind.SUCCESS)) })
        val root = f.start()
        f.tick()
        assertEquals(2, periodicCalls)
        assertNull(f.snapshot(root).result)
        f.tick()
        assertEquals(TaskResultKind.SUCCESS, f.snapshot(root).result?.kind)
    }

    @Test fun equalInputsDeduplicateAndChangedInputsConflict() = Fixture().use { f ->
        f.define()
        val first = f.start(input = IoValue.Record(mapOf("n" to IoValue.Number(2.0))))
        val again = f.tasks.start("root", f.target, TaskSpec("test", IoValue.Record(mapOf("n" to IoValue.Number(2.0))))) as TaskStart.Accepted
        assertSame(first, again.task); assertTrue(again.existing)
        assertEquals(TaskStart.Rejected(TaskFailure.KEY_CONFLICT), f.tasks.start("root", f.target, TaskSpec("test", IoValue.Number(3.0))))
    }

    @Test fun malformedValuesAndUnregisteredDefinitionsAreRejected() = Fixture().use { f ->
        f.define()
        assertEquals(TaskStart.Rejected(TaskFailure.UNKNOWN_DEFINITION), f.tasks.start("x", f.target, TaskSpec("missing")))
        assertEquals(TaskStart.Rejected(TaskFailure.INVALID_ARGUMENT), f.tasks.start("x", f.target, TaskSpec("test", IoValue.Number(Double.NaN))))
        assertEquals(TaskStart.Rejected(TaskFailure.INVALID_ARGUMENT), f.tasks.start("x", f.target, TaskSpec("test", IoValue.Text("x".repeat(17_000)))))
        assertEquals(TaskStart.Rejected(TaskFailure.INVALID_ARGUMENT), f.tasks.start("x", f.target, TaskSpec("test", timeoutMillis = -1)))
    }

    @Test fun definitionsUnregisterWithoutChangingExistingInstances() = Fixture().use { f ->
        val registered = f.tasks.register(TaskDefinition("test", { TaskDecision.Finish(TaskResult(TaskResultKind.SUCCESS)) })) as TaskRegistration.Registered
        val root = f.start()
        registered.registration.close()
        assertEquals(TaskStart.Rejected(TaskFailure.UNKNOWN_DEFINITION), f.tasks.start("new", f.target, TaskSpec("test")))
        f.tick(); assertEquals(TaskResultKind.SUCCESS, f.snapshot(root).result?.kind)
    }

    @Test fun forgedAndForeignReferencesDoNotAuthorizeAccess() = Fixture().use { f ->
        f.define(); val root = f.start()
        assertEquals(TaskLookup.Rejected(TaskFailure.NOT_FOUND), f.tasks.snapshot(TaskRef(root.id)))
        val other = f.io.owner(false, { true }) { f.scope }
        assertEquals(TaskLookup.Rejected(TaskFailure.NOT_FOUND), other.taskService.snapshot(root))
        other.close()
    }

    @Test fun wrongThreadRejectsWithoutRunningUserCode() = Fixture().use { f ->
        f.define(); val root = f.start(); val result = AtomicReference<TaskAction>()
        val thread = Thread { result.set(f.tasks.signal(TaskAddress(root, 0), "done")) }
        thread.start(); thread.join()
        assertEquals(TaskAction.Rejected(TaskFailure.WRONG_THREAD), result.get())
    }

    @Test fun staleStepSignalsAndQueuedEffectsCannotAdvanceNewStep() = Fixture().use { f ->
        var effects = 0
        f.define(reducer = TaskReducer { turn -> when (turn.event) {
            TaskEvent.Started -> TaskDecision.Stay(turn.state, listOf(TaskCommand.Effect("old")))
            is TaskEvent.Signal -> TaskDecision.Goto("monitor")
            else -> TaskDecision.Stay(turn.state)
        } }, effects = TaskEffectHandler { effects++ })
        val root = f.start(); val old = f.snapshot(root).address
        f.tasks.signal(old, "advance")
        f.tick() // Started then signal: old queued effect must be removed by Goto.
        assertEquals("monitor", f.snapshot(root).phase)
        assertEquals(TaskAction.Rejected(TaskFailure.STALE_STEP), f.tasks.signal(old, "late"))
        f.tick(2); assertEquals(0, effects)
    }

    @Test fun callbacksCannotFeedAnAlreadyCapturedTaskPump() = Fixture().use { f ->
        val seen = mutableListOf<TaskEvent>()
        f.define(reducer = TaskReducer { seen += it.event; TaskDecision.Stay(it.state) })
        var root: TaskRef? = null
        f.owner.scheduler.after(f.target, 0) { f.tasks.signal(TaskAddress(requireNotNull(root), 0), "new") }
        root = f.start()
        f.tick()
        assertEquals(listOf(TaskEvent.Started), seen)
        f.tick(); assertEquals(2, seen.size); assertTrue(seen.last() is TaskEvent.Signal)
    }

    @Test fun effectsExecuteLaterAndReplyThroughStepAddress() = Fixture().use { f ->
        var effects = 0
        f.define(reducer = TaskReducer { when (val event = it.event) {
            TaskEvent.Started -> TaskDecision.Goto("effect", commands = listOf(TaskCommand.Effect("read", it.input)))
            is TaskEvent.Signal -> TaskDecision.Finish(TaskResult(TaskResultKind.SUCCESS, event.value))
            else -> TaskDecision.Stay(it.state)
        } }, effects = TaskEffectHandler { effect -> effects++; f.tasks.signal(effect.address, "read", effect.value) })
        val root = f.start(input = IoValue.Text("value"))
        f.tick(); assertEquals(0, effects)
        f.tick(); assertEquals(1, effects); assertNull(f.snapshot(root).result)
        f.tick(); assertEquals(IoValue.Text("value"), f.snapshot(root).result?.value)
    }

    @Test fun effectKeysDoNotExecuteTwiceWithinOneStep() = Fixture().use { f ->
        var effects = 0
        f.define(reducer = TaskReducer { TaskDecision.Stay(it.state, listOf(TaskCommand.Effect("once"))) },
            effects = TaskEffectHandler { effects++ })
        val root = f.start(); f.tick(2)
        f.tasks.signal(f.snapshot(root).address, "again"); f.tick(3)
        assertEquals(1, effects)
    }

    @Test fun effectFailureIsAnEventNotAutomaticParentFailure() = Fixture().use { f ->
        f.define(reducer = TaskReducer { when (val event = it.event) {
            TaskEvent.Started -> TaskDecision.Stay(it.state, listOf(TaskCommand.Effect("boom")))
            is TaskEvent.EffectFailed -> TaskDecision.Finish(TaskResult(TaskResultKind.NEEDS_REVIEW))
            else -> TaskDecision.Stay(it.state)
        } }, effects = TaskEffectHandler { error("failed") })
        val root = f.start(); f.tick(3)
        assertEquals(TaskResultKind.NEEDS_REVIEW, f.snapshot(root).result?.kind)
    }

    @Test fun childFailureDoesNotKillParentOrSibling() = Fixture().use { f ->
        f.define("fail", TaskReducer { TaskDecision.Finish(TaskResult(TaskResultKind.FAILURE)) })
        f.define("wait")
        f.define(reducer = TaskReducer { when (val event = it.event) {
            TaskEvent.Started -> TaskDecision.Stay(it.state, listOf(TaskCommand.Spawn("a", TaskSpec("fail")), TaskCommand.Spawn("b", TaskSpec("wait"))))
            is TaskEvent.ChildFinished -> TaskDecision.Stay(IoValue.Text(event.key))
            else -> TaskDecision.Stay(it.state)
        } })
        val root = f.start(); f.tick(4)
        val parent = f.snapshot(root)
        assertEquals(IoValue.Text("a"), parent.state)
        assertNull(parent.result)
        assertEquals(TaskResultKind.FAILURE, f.snapshot(parent.children.getValue("a")).result?.kind)
        assertNull(f.snapshot(parent.children.getValue("b")).result)
    }

    @Test fun awaitAnyLeavesOtherChildrenAlive() = Fixture().use { f ->
        f.define("done", TaskReducer { TaskDecision.Finish(TaskResult(TaskResultKind.SUCCESS)) }); f.define("wait")
        f.define(reducer = TaskReducer { when (val event = it.event) {
            TaskEvent.Started -> TaskDecision.Stay(it.state, listOf(TaskCommand.Spawn("a", TaskSpec("done")),
                TaskCommand.Spawn("b", TaskSpec("wait")), TaskCommand.AwaitChildren(setOf("a", "b"), ChildWaitMode.ANY)))
            is TaskEvent.ChildrenReady -> TaskDecision.Goto("one-completed", IoValue.Bool(true))
            else -> TaskDecision.Stay(it.state)
        } })
        val root = f.start(); f.tick(5)
        assertEquals("one-completed", f.snapshot(root).phase)
        assertNull(f.snapshot(f.snapshot(root).children.getValue("b")).result)
    }

    @Test fun awaitAllSupportsDeploymentThenMonitoringHandoff() = Fixture().use { f ->
        f.define("deploy", TaskReducer { TaskDecision.Finish(TaskResult(TaskResultKind.SUCCESS, it.input)) })
        f.define("monitor")
        f.define(reducer = TaskReducer { when (val event = it.event) {
            TaskEvent.Started -> TaskDecision.Goto("deploying", commands = listOf(TaskCommand.Spawn("deployment", TaskSpec("deploy")),
                TaskCommand.AwaitChildren(setOf("deployment"))))
            is TaskEvent.ChildrenReady -> TaskDecision.Goto("starting-monitor", commands = listOf(TaskCommand.Spawn("monitor", TaskSpec("monitor"))))
            is TaskEvent.ChildStarted -> if (event.key == "monitor") TaskDecision.Goto("monitoring") else TaskDecision.Stay(it.state)
            else -> TaskDecision.Stay(it.state)
        } })
        val root = f.start(); f.tick(7)
        assertEquals("monitoring", f.snapshot(root).phase)
        assertEquals(TaskStatus.FINISHED, f.snapshot(f.snapshot(root).children.getValue("deployment")).status)
        assertNull(f.snapshot(f.snapshot(root).children.getValue("monitor")).result)
    }

    @Test fun failedChildCreationIsReportedWithoutPretendingToMonitor() = Fixture().use { f ->
        f.define(reducer = TaskReducer { when (val event = it.event) {
            TaskEvent.Started -> TaskDecision.Goto("starting", commands = listOf(TaskCommand.Spawn("monitor", TaskSpec("missing"))))
            is TaskEvent.ChildRejected -> TaskDecision.Goto("start-failed", IoValue.Text(event.reason.name))
            else -> TaskDecision.Stay(it.state)
        } })
        val root = f.start(); f.tick(2)
        assertEquals("start-failed", f.snapshot(root).phase)
        assertTrue(f.snapshot(root).children.isEmpty())
    }

    @Test fun finishingParentWaitsForChildrenWithoutCallingThemCancelled() = Fixture().use { f ->
        f.define("child", TaskReducer { if (it.event is TaskEvent.Signal) TaskDecision.Finish(TaskResult(TaskResultKind.SUCCESS)) else TaskDecision.Stay(it.state) })
        f.define(reducer = TaskReducer { when (val event = it.event) {
            TaskEvent.Started -> TaskDecision.Stay(it.state, listOf(TaskCommand.Spawn("child", TaskSpec("child"))))
            is TaskEvent.ChildStarted -> TaskDecision.Finish(TaskResult(TaskResultKind.SUCCESS))
            else -> TaskDecision.Stay(it.state)
        } })
        val root = f.start(); f.tick(3)
        assertEquals(TaskStatus.CLOSING, f.snapshot(root).status)
        val child = f.snapshot(root).children.getValue("child")
        f.tasks.signal(f.snapshot(child).address, "finish"); f.tick()
        assertEquals(TaskResultKind.SUCCESS, f.snapshot(root).result?.kind)
    }

    @Test fun closingDeadlineProducesReviewAndCancelsChildren() = Fixture().use { f ->
        f.define("wait")
        f.define(reducer = TaskReducer { when (val event = it.event) {
            TaskEvent.Started -> TaskDecision.Stay(it.state, listOf(TaskCommand.Spawn("child", TaskSpec("wait"))))
            is TaskEvent.ChildStarted -> TaskDecision.Finish(TaskResult(TaskResultKind.SUCCESS), graceMillis = 100)
            else -> TaskDecision.Stay(it.state)
        } })
        val root = f.start(); f.tick(4)
        assertEquals(TaskResultKind.NEEDS_REVIEW, f.snapshot(root).result?.kind)
        assertEquals(TaskResultKind.CANCELLED, f.snapshot(f.snapshot(root).children.getValue("child")).result?.kind)
    }

    @Test fun parentCancellationClosesDescendantsAndForgetIsExplicit() = Fixture().use { f ->
        f.define("child")
        f.define(reducer = TaskReducer { if (it.event == TaskEvent.Started) TaskDecision.Stay(it.state,
            listOf(TaskCommand.Spawn("child", TaskSpec("child")))) else TaskDecision.Stay(it.state) })
        val root = f.start(); f.tick(2)
        assertEquals(TaskAction.Rejected(TaskFailure.CHILDREN_ACTIVE), f.tasks.forget(root))
        val child = f.snapshot(root).children.getValue("child")
        f.tasks.cancel(root)
        assertEquals(TaskResultKind.CANCELLED, f.snapshot(child).result?.kind)
        assertEquals(TaskAction.Accepted, f.tasks.forget(root))
        assertEquals(TaskLookup.Rejected(TaskFailure.NOT_FOUND), f.tasks.snapshot(child))
        assertNotEquals(root, f.start())
    }

    @Test fun scopeChangesExpireTasksEvenWithoutTaskQueries() = Fixture().use { f ->
        var effects = 0
        f.define(reducer = TaskReducer { TaskDecision.Stay(it.state, listOf(TaskCommand.Effect("later"))) }, effects = TaskEffectHandler { effects++ })
        val root = f.start(); f.tick()
        f.scope = f.scope.copy(epoch = 1); f.tick()
        assertEquals(0, effects)
        assertEquals("STALE_TARGET", f.snapshot(root).result?.reason)
        assertEquals(TaskStart.Rejected(TaskFailure.STALE_TARGET), f.tasks.start("late", f.target, TaskSpec("test")))
    }

    @Test fun ownerClosingInsideReducerCannotLaunchItsEffects() = Fixture().use { f ->
        var effects = 0
        f.define(reducer = TaskReducer { f.owner.close(); TaskDecision.Stay(it.state, listOf(TaskCommand.Effect("late"))) },
            effects = TaskEffectHandler { effects++ })
        val root = f.start(); f.tick()
        assertEquals(0, effects)
        assertEquals(TaskLookup.Rejected(TaskFailure.OWNER_CLOSED), f.tasks.snapshot(root))
    }

    @Test fun timerAndTimeoutAreEventsNotImplicitSuccess() = Fixture().use { f ->
        val events = mutableListOf<TaskEvent>()
        f.define(reducer = TaskReducer { events += it.event; TaskDecision.Stay(it.state,
            if (it.event == TaskEvent.Started) listOf(TaskCommand.After("timer", 100)) else emptyList()) })
        val root = (f.tasks.start("root", f.target, TaskSpec("test", timeoutMillis = 200)) as TaskStart.Accepted).task
        f.tick(5)
        assertEquals(1, events.count { it == TaskEvent.TimedOut })
        assertEquals(1, events.count { it is TaskEvent.Timer })
        assertNull(f.snapshot(root).result)
    }

    @Test fun terminalRecordsAndQueueHaveExplicitLimits() = Fixture(maxRecords = 1, maxActive = 1, maxQueue = 2).use { f ->
        f.define(); val root = f.start()
        assertEquals(TaskStart.Rejected(TaskFailure.LIMIT_EXCEEDED), f.tasks.start("second", f.target, TaskSpec("test")))
        assertEquals(TaskAction.Accepted, f.tasks.signal(TaskAddress(root, 0), "one"))
        assertEquals(TaskAction.Rejected(TaskFailure.QUEUE_FULL), f.tasks.signal(TaskAddress(root, 0), "two"))
        f.tasks.cancel(root)
        assertEquals(TaskStart.Rejected(TaskFailure.LIMIT_EXCEEDED), f.tasks.start("second", f.target, TaskSpec("test")))
        f.tasks.forget(root)
        assertTrue(f.tasks.start("second", f.target, TaskSpec("test")) is TaskStart.Accepted)
    }

    @Test fun roundRobinLetsSiblingProgressUnderASignalBurst() = Fixture().use { f ->
        val seen = mutableListOf<String>()
        f.define(reducer = TaskReducer { seen += (it.input as IoValue.Text).value; TaskDecision.Stay(it.state) })
        val a = f.start(key = "a", input = IoValue.Text("a")); f.start(key = "b", input = IoValue.Text("b"))
        repeat(8) { f.tasks.signal(TaskAddress(a, 0), "burst") }
        f.tick()
        assertEquals(listOf("a", "b"), seen.take(2))
        assertTrue(seen.count { it == "a" } <= 2)
    }

    @Test fun standardSequenceCarriesOutputsAndStopsOnChildFailure() = Fixture().use { f ->
        val seen = mutableListOf<IoValue>()
        f.define("echo", TaskReducer { seen += it.input; TaskDecision.Finish(TaskResult(TaskResultKind.SUCCESS, it.input)) })
        f.define("fail", TaskReducer { TaskDecision.Finish(TaskResult(TaskResultKind.FAILURE, reason = "DECLINED")) })
        assertTrue(f.tasks.register(TaskDefinitions.sequence("sequence", listOf(
            TaskSequenceStep(TaskSpec("echo"), TaskInputSource.ROOT),
            TaskSequenceStep(TaskSpec("echo"), TaskInputSource.PREVIOUS),
            TaskSequenceStep(TaskSpec("fail")),
            TaskSequenceStep(TaskSpec("echo", IoValue.Text("must-not-run"))),
        ))) is TaskRegistration.Registered)
        val root = f.start("sequence", input = IoValue.Text("carry")); f.tick(12)
        assertEquals(listOf(IoValue.Text("carry"), IoValue.Text("carry")), seen)
        assertEquals("DECLINED", f.snapshot(root).result?.reason)
        assertEquals(3, f.snapshot(root).children.size)
    }

    @Test fun standardDelayThenAwaitSignalDoesNotCompleteOnSubmission() = Fixture().use { f ->
        f.tasks.register(TaskDefinitions.delay("delay", 100))
        f.tasks.register(TaskDefinitions.awaitSignal("wait", "confirmed"))
        f.tasks.register(TaskDefinitions.sequence("sequence", listOf(
            TaskSequenceStep(TaskSpec("delay")), TaskSequenceStep(TaskSpec("wait")),
        )))
        val root = f.start("sequence"); f.tick(9)
        assertNull(f.snapshot(root).result)
        val waiting = f.snapshot(root).children.getValue("step.1")
        f.tasks.signal(f.snapshot(waiting).address, "not-confirmed"); f.tick()
        assertNull(f.snapshot(root).result)
        f.tasks.signal(f.snapshot(waiting).address, "confirmed", IoValue.Number(2.0)); f.tick(3)
        assertEquals(IoValue.Number(2.0), f.snapshot(root).result?.value)
    }

    @Test fun partialChildAdmissionDoesNotKillSuccessfulChildren() = Fixture().use { f ->
        f.define("wait")
        val events = mutableListOf<TaskEvent>()
        f.define(reducer = TaskReducer { events += it.event; when (it.event) {
            TaskEvent.Started -> TaskDecision.Stay(it.state, listOf(TaskCommand.Spawn("good", TaskSpec("wait")),
                TaskCommand.Spawn("bad", TaskSpec("missing")), TaskCommand.AwaitChildren(setOf("good", "bad"))))
            else -> TaskDecision.Stay(it.state)
        } })
        val root = f.start(); f.tick(5)
        assertNull(f.snapshot(root).result)
        assertNull(f.snapshot(f.snapshot(root).children.getValue("good")).result)
        assertTrue(events.any { it is TaskEvent.ChildRejected })
        assertTrue(events.any { it is TaskEvent.ChildrenWaitRejected })
    }

    @Test fun wholeDecisionIsCopiedBeforeAnyEffectCanRun() = Fixture().use { f ->
        var effects = 0
        f.define(reducer = TaskReducer { TaskDecision.Stay(it.state, listOf(
            TaskCommand.Effect("one"), TaskCommand.Effect("bad", IoValue.Number(Double.POSITIVE_INFINITY)),
        )) }, effects = TaskEffectHandler { effects++ })
        val root = f.start(); f.tick(3)
        assertEquals(0, effects)
        assertEquals(TaskResultKind.FAILURE, f.snapshot(root).result?.kind)
    }

    @Test fun oldCapturedBoundariesCannotConsumeNewerSignals() = Fixture().use { f ->
        val seen = mutableListOf<TaskEvent>()
        f.define(reducer = TaskReducer { seen += it.event; TaskDecision.Stay(it.state) })
        val root = f.start()
        f.now = 100_000_000L
        val old = f.io.captureBoundary()
        f.io.captureBoundary()
        f.tasks.signal(f.snapshot(root).address, "new")
        f.io.drain(old, maxCallbacks = 32, maxNanos = Long.MAX_VALUE)
        assertEquals(listOf(TaskEvent.Started), seen)
        f.tick(); assertTrue(seen.last() is TaskEvent.Signal)
    }

    @Test fun decisionHelpersDeferEffectsAndPreserveIndependentPayloads() = Fixture().use { f ->
        val state = IoValue.Number(3.0)
        val payload = IoValue.Text("target")
        var calls = 0
        f.define(reducer = TaskReducer { turn -> when (val event = turn.event) {
            TaskEvent.Started -> TaskDecisions.enterWithTimer("confirm", state, "poll", 100, payload)
            is TaskEvent.Timer -> {
                assertEquals("poll", event.key)
                TaskDecisions.enterWithEffect("confirm", turn.state, "read-status", event.value)
            }
            is TaskEvent.Signal -> TaskDecision.Finish(TaskResult(TaskResultKind.SUCCESS, event.value))
            else -> TaskDecision.Stay(turn.state)
        } }, effects = TaskEffectHandler { effect ->
            calls++
            assertEquals("read-status", effect.key)
            assertEquals(payload, effect.value)
            assertEquals(TaskAction.Accepted, f.tasks.reply(effect, "confirmed", effect.value))
        })
        val root = f.start()
        f.tick(); assertEquals(0, calls); assertEquals(state, f.snapshot(root).state)
        f.tick(); assertEquals(0, calls) // Timer only schedules a later effect.
        // Timer 到期也经冻结工作集回投，不承诺固定第几个 drain 执行 effect。
        repeat(10) { if (calls == 0) f.tick() }
        assertEquals(1, calls); assertNull(f.snapshot(root).result)
        f.tick(3); assertEquals(payload, f.snapshot(root).result?.value)
    }

    @Test fun samePhaseTimerHelperInvalidatesOldRepliesWithoutAutomaticallyRepeatingEffect() = Fixture().use { f ->
        var captured: TaskEffect? = null
        var calls = 0
        f.define(reducer = TaskReducer { turn -> when (turn.event) {
            TaskEvent.Started -> TaskDecisions.enterWithEffect("poll", turn.input, "inspect")
            is TaskEvent.Signal -> TaskDecisions.enterWithTimer("poll", turn.state, "wake", 100)
            else -> TaskDecision.Stay(turn.state) // Business explicitly elects not to act on Timer.
        } }, effects = TaskEffectHandler { effect ->
            calls++; captured = effect
            assertEquals(TaskAction.Accepted, f.tasks.reply(effect, "wait"))
        })
        val root = f.start()
        f.tick(3)
        assertEquals("poll", f.snapshot(root).phase)
        assertEquals(2L, f.snapshot(root).stepVersion)
        assertEquals(TaskAction.Rejected(TaskFailure.STALE_STEP), f.tasks.reply(checkNotNull(captured), "late"))
        f.tick(4); assertEquals(1, calls); assertNull(f.snapshot(root).result)
    }

    @Test fun replyHelperExposesBackpressureWithoutRetryOrCancellation() = Fixture(maxQueue = 1).use { f ->
        f.define(); val root = f.start(); f.tick()
        val effect = TaskEffect(f.snapshot(root).address, "read", IoValue.Null)
        assertEquals(TaskAction.Accepted, f.tasks.reply(effect, "one"))
        assertEquals(TaskAction.Rejected(TaskFailure.QUEUE_FULL), f.tasks.reply(effect, "two"))
        f.tick(); assertNull(f.snapshot(root).result)
        assertEquals(TaskAction.Accepted, f.tasks.reply(effect, "three"))
    }

    @Test fun replyHelperDoesNotMarshalWorkerCallsOntoHostThread() = Fixture().use { f ->
        f.define(); val root = f.start(); f.tick()
        val effect = TaskEffect(f.snapshot(root).address, "read", IoValue.Null)
        val result = AtomicReference<TaskAction>()
        Thread { result.set(f.tasks.reply(effect, "worker-result")) }.apply { start(); join() }
        assertEquals(TaskAction.Rejected(TaskFailure.WRONG_THREAD), result.get())
        assertNull(f.snapshot(root).result)
    }

    private class CapturedLog : Logger("task-test-captured", null) {
        val records = mutableListOf<LogRecord>()
        var fail = false
        override fun log(record: LogRecord) {
            if (fail) error("diagnostic sink failure")
            records += record
        }
    }

    @Test fun reducerFieldFailureLogsContextAndCauseWithoutCopyingPayloadIntoDiagnostics() {
        val log = CapturedLog()
        Fixture(logger = log).use { f ->
            f.define(reducer = TaskReducer { it.input.requireLong("interval"); TaskDecision.Stay(it.state) })
            val root = f.start(input = IoValue.Record(mapOf("private" to IoValue.Text("SECRET_PAYLOAD"))))
            f.tick()
            assertEquals("REDUCER_OR_DECISION_FAILED", f.snapshot(root).result?.reason)
            val record = log.records.single()
            assertTrue(record.message.contains("definition=test"))
            assertTrue(record.message.contains("task=${root.id}"))
            assertTrue(record.message.contains("phase=start step=0"))
            assertTrue(record.message.contains("owner="))
            assertFalse(record.message.contains("SECRET_PAYLOAD"))
            assertTrue(record.thrown is IllegalArgumentException)
            assertTrue(record.thrown.message!!.contains("interval"))
            assertFalse(record.thrown.stackTrace.isEmpty())
        }
    }

    @Test fun effectFailureLogsOriginalExceptionAndStillDeliversFailureEvent() {
        val log = CapturedLog()
        val cause = IllegalStateException("failed operation")
        Fixture(logger = log).use { f ->
            val fallback = TaskFallback(TaskResult(TaskResultKind.NEEDS_REVIEW), TaskResult(TaskResultKind.FAILURE),
                ChildClosePolicy.CANCEL, 0, TaskReducer { TaskDecision.Stay(it.state) })
            f.define(reducer = TaskReducer { if (it.event == TaskEvent.Started)
                TaskDecisions.enterWithEffect("work", it.input, "query") else fallback.handle(it) },
                effects = TaskEffectHandler { throw cause })
            val root = f.start(); f.tick(3)
            assertEquals(TaskResultKind.NEEDS_REVIEW, f.snapshot(root).result?.kind)
            val record = log.records.single()
            assertTrue(record.message.contains("code=EFFECT_FAILED"))
            assertTrue(record.message.contains("phase=work step=1 effect=query"))
            assertSame(cause, record.thrown)
        }
    }

    @Test fun invalidDecisionIsDiagnosedBeforeAnyEffectExecutes() {
        val log = CapturedLog()
        Fixture(logger = log).use { f ->
            f.define(reducer = TaskReducer { TaskDecisions.enterWithTimer("wait", it.state, "wake", -1) })
            val root = f.start(); f.tick()
            assertEquals(TaskResultKind.FAILURE, f.snapshot(root).result?.kind)
            assertEquals(1, log.records.size)
            assertTrue(log.records.single().thrown is IllegalArgumentException)
        }
    }

    @Test fun diagnosticSinkFailureDoesNotReplaceOriginalTaskFailureHandling() {
        val log = CapturedLog().apply { fail = true }
        Fixture(logger = log).use { f ->
            f.define("reducer", TaskReducer { error("bad reducer") })
            val reducer = f.start("reducer", "r"); f.tick()
            assertEquals("REDUCER_OR_DECISION_FAILED", f.snapshot(reducer).result?.reason)
            f.define("effect", TaskReducer { when (it.event) {
                TaskEvent.Started -> TaskDecisions.enterWithEffect("run", it.input)
                is TaskEvent.EffectFailed -> TaskDecision.Finish(TaskResult(TaskResultKind.NEEDS_REVIEW))
                else -> TaskDecision.Stay(it.state)
            } }, TaskEffectHandler { error("bad effect") })
            val effect = f.start("effect", "e"); f.tick(3)
            assertEquals(TaskResultKind.NEEDS_REVIEW, f.snapshot(effect).result?.kind)
        }
    }

    @Test fun optedInFallbackEndsOnlyTheFailingChild() = Fixture().use { f ->
        val fallback = TaskFallback(TaskResult(TaskResultKind.NEEDS_REVIEW), TaskResult(TaskResultKind.FAILURE),
            ChildClosePolicy.CANCEL, 0, TaskReducer { TaskDecision.Stay(it.state) })
        f.define("bad", TaskReducer { if (it.event == TaskEvent.Started)
            TaskDecisions.enterWithEffect("run", it.input) else fallback.handle(it) }, TaskEffectHandler { error("child") })
        f.define("sibling")
        f.define(reducer = TaskReducer { TaskDecision.Stay(it.state, if (it.event == TaskEvent.Started)
            listOf(TaskCommand.Spawn("bad", TaskSpec("bad")), TaskCommand.Spawn("sibling", TaskSpec("sibling"))) else emptyList()) })
        val root = f.start(); f.tick(6)
        val children = f.snapshot(root).children
        assertEquals(TaskResultKind.NEEDS_REVIEW, f.snapshot(children.getValue("bad")).result?.kind)
        assertNull(f.snapshot(children.getValue("sibling")).result)
        assertNull(f.snapshot(root).result)
    }

    @Test fun rawDefinitionsDoNotAcquireAnImplicitFallbackPolicy() = Fixture().use { f ->
        val events = mutableListOf<TaskEvent>()
        f.define(reducer = TaskReducer { events += it.event; TaskDecision.Stay(it.state,
            if (it.event == TaskEvent.Started) listOf(TaskCommand.Effect("bad")) else emptyList()) },
            effects = TaskEffectHandler { error("raw") })
        val root = (f.tasks.start("raw", f.target, TaskSpec("test", timeoutMillis = 200)) as TaskStart.Accepted).task
        f.tick(8)
        assertTrue(events.any { it is TaskEvent.EffectFailed })
        assertEquals(1, events.count { it == TaskEvent.TimedOut })
        assertNull(f.snapshot(root).result)
    }
}
