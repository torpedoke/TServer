package tserver.runtime.application

import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import java.util.concurrent.atomic.AtomicReference

class ApplicationCycleTest {
    @Test
    fun `refresh scope between lifecycle stages and publish after the room step`() {
        val stages = mutableListOf<String>()
        val cycle = ApplicationCycle(
            updateScope = { stages += "scope" }, drainOperations = { stages += "operations" },
            acceptInput = { stages += "input" }, drainControls = { stages += "controls" },
            stepRoom = { stages += "room" }, publish = { stages += "publish" },
            advanceRuntimeLifecycle = { stages += "lifecycle" },
            drainIoCallbacks = { stages += "io" },
        )
        cycle.step()
        assertEquals(
            listOf(
                "scope",
                "operations",
                "scope",
                "input",
                "controls",
                "scope",
                "lifecycle",
                "scope",
                "io",
                "scope",
                "room",
                "publish",
            ),
            stages,
        )
        val failure = AtomicReference<Throwable>()
        Thread { try { cycle.step() } catch (error: Throwable) { failure.set(error) } }.apply { start(); join(2000) }
        assertTrue(failure.get() is IllegalStateException)
        assertEquals(12, stages.size)
    }

    @Test
    fun `io hooks are optional so hosts without a runtime keep the previous order`() {
        val stages = mutableListOf<String>()
        val cycle = ApplicationCycle(
            updateScope = { stages += "scope" }, drainOperations = { stages += "operations" },
            acceptInput = { stages += "input" }, drainControls = { stages += "controls" },
            stepRoom = { stages += "room" }, publish = { stages += "publish" },
        )
        cycle.step()
        assertEquals(
            listOf("scope", "operations", "scope", "input", "controls", "scope", "room", "publish"),
            stages,
        )
    }

    @Test
    fun `reject recursion and reset the stepping flag after failure`() {
        var fail = true
        lateinit var cycle: ApplicationCycle
        cycle = ApplicationCycle({}, {
            assertThrows(IllegalStateException::class.java) { cycle.step() }
            if (fail) error("backend failed")
        }, {}, {}, {}, {})
        assertThrows(IllegalStateException::class.java) { cycle.step() }
        fail = false
        cycle.step()
    }
}
