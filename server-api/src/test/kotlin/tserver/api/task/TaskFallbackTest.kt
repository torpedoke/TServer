package tserver.api.task

import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import tserver.api.io.IoValue

class TaskFallbackTest {
    private fun turn(event: TaskEvent) = TaskTurn(TaskAddress(TaskRef("task"), 2), "confirm", IoValue.Text("input"), IoValue.Number(3.0), event)

    @Test fun errorResultsAndChildrenPolicyAreExplicitAndPreserved() {
        val effect = TaskResult(TaskResultKind.NEEDS_REVIEW, reason = "ambiguous-effect")
        val timeout = TaskResult(TaskResultKind.FAILURE, reason = "deadline")
        val fallback = TaskFallback(effect, timeout, ChildClosePolicy.WAIT, 123, TaskReducer { error("not unhandled") })
        val failed = fallback.handle(turn(TaskEvent.EffectFailed("write"))) as TaskDecision.Finish
        assertSame(effect, failed.result); assertEquals(ChildClosePolicy.WAIT, failed.children); assertEquals(123, failed.graceMillis)
        val expired = fallback.handle(turn(TaskEvent.TimedOut)) as TaskDecision.Finish
        assertSame(timeout, expired.result); assertEquals(ChildClosePolicy.WAIT, expired.children)
    }

    @Test fun unhandledDelegateGetsExactTurnAndCanChooseAnyDecision() {
        val input = turn(TaskEvent.Timer("other", IoValue.Null))
        val decision = TaskDecision.Stay(input.state)
        val fallback = TaskFallback(TaskResult(TaskResultKind.FAILURE), TaskResult(TaskResultKind.CANCELLED), ChildClosePolicy.CANCEL, 0,
            TaskReducer { assertSame(input, it); decision })
        assertSame(decision, fallback.handle(input))
    }

    @Test fun explicitBusinessBranchOverridesFallbackWithoutRewritingDefinitionSemantics() {
        val fallback = TaskFallback(TaskResult(TaskResultKind.FAILURE), TaskResult(TaskResultKind.FAILURE), ChildClosePolicy.CANCEL, 0,
            TaskReducer { TaskDecision.Stay(it.state) })
        val reducer = TaskReducer { turn -> when (turn.event) {
            TaskEvent.TimedOut -> TaskDecision.Stay(turn.state)
            else -> fallback.handle(turn)
        } }
        assertTrue(reducer.reduce(turn(TaskEvent.TimedOut)) is TaskDecision.Stay)
        assertTrue(fallback.handle(turn(TaskEvent.EffectFailed("write"))) is TaskDecision.Finish)
    }

    @Test fun unknownSignalsAndChildNoticesAreNotImplicitFailures() {
        var delegated = 0
        val fallback = TaskFallback(TaskResult(TaskResultKind.FAILURE), TaskResult(TaskResultKind.FAILURE), ChildClosePolicy.CANCEL, 0,
            TaskReducer { delegated++; TaskDecision.Stay(it.state) })
        val events = listOf(TaskEvent.Signal("typo", IoValue.Null), TaskEvent.ChildStarted("child", TaskRef("c")),
            TaskEvent.ChildRejected("child", TaskFailure.QUEUE_FULL), TaskEvent.Started)
        for (event in events) assertTrue(fallback.handle(turn(event)) is TaskDecision.Stay)
        assertEquals(events.size, delegated)
    }

    @Test fun invalidErrorSuccessAndGraceAreRejected() {
        val failure = TaskResult(TaskResultKind.FAILURE)
        val success = TaskResult(TaskResultKind.SUCCESS)
        val stay = TaskReducer { TaskDecision.Stay(it.state) }
        assertThrows(IllegalArgumentException::class.java) { TaskFallback(success, failure, ChildClosePolicy.WAIT, 0, stay) }
        assertThrows(IllegalArgumentException::class.java) { TaskFallback(failure, success, ChildClosePolicy.WAIT, 0, stay) }
        for (grace in listOf(-1L, 86_400_001L)) {
            assertThrows(IllegalArgumentException::class.java) { TaskFallback(failure, failure, ChildClosePolicy.WAIT, grace, stay) }
        }
    }
}
