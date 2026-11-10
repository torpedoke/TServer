package tserver.api.task

import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import tserver.api.HostCapability
import tserver.api.io.IoValue

class PluginTaskContractTest {
    @Test fun commandCollectionsAndSnapshotsDoNotLeakMutableLists() {
        val commands = mutableListOf<TaskCommand>(TaskCommand.After("timer", 10))
        val decision = TaskDecision.Stay(IoValue.Null, commands)
        commands.clear()
        assertEquals(1, decision.commands.size)
        assertThrows(UnsupportedOperationException::class.java) { (decision.commands as MutableList).clear() }
        val refs = mutableMapOf("a" to TaskRef("a"))
        val snapshot = TaskSnapshot(TaskRef("root"), null, "test", "start", 0, TaskStatus.RUNNING, IoValue.Null, null, refs)
        refs.clear()
        assertEquals(1, snapshot.children.size)
        assertThrows(UnsupportedOperationException::class.java) { (snapshot.children as MutableMap).clear() }
    }
    @Test fun waitsAndResultBatchesFreezeCallerCollections() {
        val keys = mutableSetOf("a")
        val waiting = TaskCommand.AwaitChildren(keys)
        val rejected = TaskEvent.ChildrenWaitRejected(keys, TaskFailure.NOT_FOUND)
        keys.clear()
        assertEquals(setOf("a"), waiting.keys)
        assertEquals(setOf("a"), rejected.keys)
        val results = mutableMapOf("a" to TaskResult(TaskResultKind.SUCCESS))
        val ready = TaskEvent.ChildrenReady(results)
        results.clear()
        assertEquals(1, ready.results.size)
    }
    @Test fun unsupportedIsExplicitAndCapabilityNameIsStable() {
        assertEquals("core.tasks", HostCapability.TASKS.id)
        assertEquals(TaskRegistration.Rejected(TaskFailure.UNSUPPORTED), PluginTasks.Unsupported.register(TaskDefinition("test", { TaskDecision.Stay(it.state) })))
        assertEquals(TaskLookup.Rejected(TaskFailure.UNSUPPORTED), PluginTasks.Unsupported.snapshot(TaskRef("missing")))
        assertEquals(TaskAction.Rejected(TaskFailure.UNSUPPORTED), PluginTasks.Unsupported.cancel(TaskRef("missing")))
    }
}
