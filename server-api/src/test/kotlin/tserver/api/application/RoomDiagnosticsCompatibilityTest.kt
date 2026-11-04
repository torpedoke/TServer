package tserver.api.application

import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import tserver.room.*
import java.time.Instant

/** API14 current-only immutable constructor; historical descriptors are deliberately not bridged. */
class RoomDiagnosticsCompatibilityTest {
    private val room = RoomRef(ServerRef(ClusterId("test"), ServerId("diagnostics")), RoomInstanceId("room"))
    private val originalTypes: Array<Class<*>> = arrayOf(
        RoomRef::class.java, String::class.java, Instant::class.java, java.lang.Long.TYPE,
        RoomConfigurationDiagnostic::class.java, List::class.java, List::class.java, List::class.java,
        List::class.java, List::class.java, List::class.java, List::class.java,
    )
    @Test fun currentConstructorCarriesAllFactsAndHistoricalDescriptorIsAbsent() {
        val constructors = RoomDiagnosticsSnapshot::class.java.declaredConstructors.filterNot { it.isSynthetic }
        assertEquals(1, constructors.size)
        assertEquals(15, constructors.single().parameterCount)
        assertThrows(NoSuchMethodException::class.java) { RoomDiagnosticsSnapshot::class.java.getConstructor(*originalTypes) }
        val snapshot = RoomDiagnosticsSnapshot(room, "RUNNING", Instant.EPOCH, 1L, null,
            emptyList(), emptyList(), emptyList(), emptyList(), emptyList(), emptyList())
        assertNull(snapshot.writers)
        assertNull(snapshot.automation)
        assertNull(snapshot.startAttempt)
        assertEquals(room, snapshot.room)
        assertThrows(UnsupportedOperationException::class.java) { (snapshot.presentations as MutableList<*>).clear() }
    }

    @Test fun currentKotlinDefaultsDoNotFabricateStartFacts() {
        val snapshot = RoomDiagnosticsSnapshot(room, "RUNNING", Instant.EPOCH, 1L, null,
            emptyList(), emptyList(), emptyList(), emptyList(), emptyList(), emptyList())
        assertTrue(snapshot.presentations.isEmpty())
        assertNull(snapshot.writers)
        assertNull(snapshot.automation)
        assertNull(snapshot.startAttempt)
    }

    @Test fun currentDiagnosticsUseOnlyReadOnlyGettersAndDetachedCollections() {
        val plugins = mutableListOf<PluginRuntimeDiagnostic>()
        val writers = RoomWriterDiagnostic("teams", "settings", "members", "moderator")
        val automation = RoomAutomationDiagnostic(17, 2, true, 3, 4, 5, "SCOPE_EXECUTION_UNCERTAIN")
        val start = tserver.api.RoomStartAttempt(1, 1, tserver.api.RoomStartState.FAILED, "map", "START_LOAD_FAILED", "invalid map")
        val snapshot = RoomDiagnosticsSnapshot(room, "RUNNING", Instant.EPOCH, 1, null, plugins, emptyList(),
            emptyList(), emptyList(), emptyList(), emptyList(), emptyList(), writers, automation, start)
        assertSame(start, snapshot.startAttempt)
        assertSame(writers, snapshot.writers)
        assertSame(automation, snapshot.automation)
        assertEquals(17L, snapshot.automation!!.boundary)
        assertEquals("moderator", snapshot.writers!!.moderation)
        plugins += PluginRuntimeDiagnostic("later", true, true, false, "ACTIVE", emptyList(), emptyList(), emptyList())
        assertTrue(snapshot.plugins.isEmpty())
        assertTrue(RoomDiagnosticsSnapshot::class.java.methods.none { it.name == "setWriters" || it.name == "setAutomation" || it.name == "setStartAttempt" })
        assertThrows(UnsupportedOperationException::class.java) { (snapshot.plugins as MutableList<*>).clear() }
    }

    @Test fun automationDiagnosticsRejectUnboundedTextAndInvalidCounters() {
        for (code in listOf("error: player-secret", "Exception\nstack", "A".repeat(65), "lowercase", "")) {
            assertThrows(IllegalArgumentException::class.java) { RoomAutomationDiagnostic(0, 0, false, 0, 0, 0, code) }
        }
        assertThrows(IllegalArgumentException::class.java) { RoomAutomationDiagnostic(-1, 0, false, 0, 0, 0, null) }
        assertThrows(IllegalArgumentException::class.java) { RoomAutomationDiagnostic(0, -1, false, 0, 0, 0, null) }
        assertThrows(IllegalArgumentException::class.java) { RoomAutomationDiagnostic(0, 0, false, -1, 0, 0, null) }
        assertThrows(IllegalArgumentException::class.java) { RoomAutomationDiagnostic(0, 0, false, 0, -1, 0, null) }
        assertThrows(IllegalArgumentException::class.java) { RoomAutomationDiagnostic(0, 0, false, 0, 0, -1, null) }
        assertEquals(Long.MAX_VALUE, RoomAutomationDiagnostic(Long.MAX_VALUE, 0, false, 0, 0, 0, null).boundary)
        assertThrows(IllegalArgumentException::class.java) { RoomWriterDiagnostic(null, null, "foreign:member", null) }
    }
}
