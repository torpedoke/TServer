package tserver.api.task

import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import tserver.api.io.IoValue

class TaskHelpersTest {
    @Test fun effectConvenienceUsesPhaseAndStateWithoutExecutingAnything() {
        val state = IoValue.Text("state")
        val decision = TaskDecisions.enterWithEffect("read", state)
        assertEquals("read", decision.phase)
        assertSame(state, decision.state)
        assertEquals(listOf(TaskCommand.Effect("read", state)), decision.commands)
    }

    @Test fun effectKeyAndPayloadAreIndependentOfPhaseAndState() {
        val state = IoValue.Number(3.0)
        val payload = IoValue.Text("target")
        val decision = TaskDecisions.enterWithEffect("confirm", state, "read-status", payload)
        assertSame(state, decision.state)
        assertEquals(listOf(TaskCommand.Effect("read-status", payload)), decision.commands)
    }

    @Test fun timerHasExplicitKeyAndNoImplicitEffectOrStatePayload() {
        val state = IoValue.Text("state")
        val decision = TaskDecisions.enterWithTimer("waiting", state, "poll", 250)
        assertEquals("waiting", decision.phase)
        assertSame(state, decision.state)
        assertEquals(listOf(TaskCommand.After("poll", 250, IoValue.Null)), decision.commands)
    }

    @Test fun timerPayloadCanDifferFromStateIncludingExplicitNullState() {
        val value = IoValue.Text("request")
        val decision = TaskDecisions.enterWithTimer("waiting", IoValue.Null, "receipt", 0, value)
        assertSame(IoValue.Null, decision.state)
        assertEquals(listOf(TaskCommand.After("receipt", 0, value)), decision.commands)
    }

    @Test fun replyUsesCapturedAddressAndPreservesPayloadAndEveryResult() {
        val effect = TaskEffect(TaskAddress(TaskRef("task"), 7), "read", IoValue.Null)
        val payload = IoValue.Record(mapOf("answer" to IoValue.Number(42.0)))
        for (result in listOf(TaskAction.Accepted) + TaskFailure.entries.map { TaskAction.Rejected(it) }) {
            var calls = 0
            val tasks = object : PluginTasks by PluginTasks.Unsupported {
                override fun signal(address: TaskAddress, name: String, value: IoValue): TaskAction {
                    calls++
                    assertSame(effect.address, address)
                    assertEquals("answer", name)
                    assertSame(payload, value)
                    return result
                }
            }
            assertSame(result, tasks.reply(effect, "answer", payload))
            assertEquals(1, calls) // no address refresh, lookup, retry or policy action
        }
    }

    @Test fun replyDefaultPayloadIsNullAndDoesNotConvertFailuresToExceptions() {
        val effect = TaskEffect(TaskAddress(TaskRef("task"), 2), "read", IoValue.Text("input"))
        val tasks = object : PluginTasks by PluginTasks.Unsupported {
            override fun signal(address: TaskAddress, name: String, value: IoValue): TaskAction {
                assertSame(IoValue.Null, value)
                return TaskAction.Rejected(TaskFailure.QUEUE_FULL)
            }
        }
        assertEquals(TaskAction.Rejected(TaskFailure.QUEUE_FULL), tasks.reply(effect, "done"))
    }
}
