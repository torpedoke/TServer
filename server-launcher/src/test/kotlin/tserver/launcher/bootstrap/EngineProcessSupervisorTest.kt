package tserver.launcher.bootstrap

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import java.util.ArrayDeque

class EngineProcessSupervisorTest {
    @Test
    fun `only explicit restart replaces worker and startup failure stops`() {
        for (last in listOf(0, 1)) {
            val exits = ArrayDeque(listOf(EngineProcess.RESTART_EXIT_CODE, last))
            var starts = 0
            var restarts = 0
            val result = superviseWorkers({ false }, { starts++; exits.removeFirst() }, { restarts++ })
            assertEquals(last, result)
            assertEquals(2, starts)
            assertEquals(1, restarts)
        }
    }

    @Test
    fun `unexpected worker failure does not trigger restart`() {
        var starts = 0
        var restarts = 0
        assertEquals(1, superviseWorkers({ false }, { starts++; 1 }, { restarts++ }))
        assertEquals(1, starts)
        assertEquals(0, restarts)
    }

    @Test
    fun `application shutdown prevents a queued restart`() {
        var stopping = false
        var restarts = 0
        assertEquals(0, superviseWorkers({ stopping }, {
            stopping = true
            EngineProcess.RESTART_EXIT_CODE
        }, { restarts++ }))
        assertEquals(0, restarts)
    }
}
