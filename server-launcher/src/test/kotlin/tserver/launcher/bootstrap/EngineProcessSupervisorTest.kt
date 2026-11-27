package tserver.launcher.bootstrap

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import java.util.ArrayDeque

class EngineProcessSupervisorTest {
    private val replace = WorkerExit.Replace("worker-intent-1", 123, 1, escalated = false)

    @Test
    fun `only a requested replacement starts another worker`() {
        for (last in listOf(0, 1)) {
            val exits = ArrayDeque(listOf(
                WorkerExit.Replace("worker-op", 101, 1, escalated = false),
                WorkerExit.Finished(last),
            ))
            var starts = 0
            var restarts = 0
            val result = superviseWorkers({ false }, {
                starts++
                exits.removeFirst()
            }, { restarts++ })
            assertEquals(last, result)
            assertEquals(2, starts)
            assertEquals(1, restarts)
        }
    }

    @Test
    fun `a bare restart exit code does not trigger replacement`() {
        var starts = 0
        var restarts = 0
        assertEquals(1, superviseWorkers({ false }, { starts++; WorkerExit.Finished(1) }, { restarts++ }))
        assertEquals(1, starts)
        assertEquals(0, restarts)
    }

    @Test
    fun `application shutdown prevents a queued restart`() {
        var stopping = false
        var restarts = 0
        assertEquals(0, superviseWorkers({ stopping }, {
            stopping = true
            WorkerExit.Replace("worker-op", 101, 75, escalated = true)
        }, { restarts++ }))
        assertEquals(0, restarts)
    }
}
