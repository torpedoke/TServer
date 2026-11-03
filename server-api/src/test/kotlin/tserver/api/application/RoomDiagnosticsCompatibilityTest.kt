package tserver.api.application

import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import tserver.room.*
import java.time.Instant

/** API 10 ordinary and Kotlin default-argument constructor descriptors must both survive API 11. */
class RoomDiagnosticsCompatibilityTest {
    private val room = RoomRef(ServerRef(ClusterId("test"), ServerId("diagnostics")), RoomInstanceId("room"))
    private val originalTypes: Array<Class<*>> = arrayOf(
        RoomRef::class.java, String::class.java, Instant::class.java, java.lang.Long.TYPE,
        RoomConfigurationDiagnostic::class.java, List::class.java, List::class.java, List::class.java,
        List::class.java, List::class.java, List::class.java, List::class.java,
    )
    private fun originalArguments(): Array<Any?> = arrayOf(
        room, "RUNNING", Instant.EPOCH, 1L, null,
        emptyList<PluginRuntimeDiagnostic>(), emptyList<PolicyProviderDiagnostic>(), emptyList<PolicyDecisionDiagnostic>(),
        emptyList<ProtectionDiagnostic>(), emptyList<IntentDiagnostic>(), emptyList<AdmissionDiagnostic>(), emptyList<PresentationDiagnostic>(),
    )

    @Test fun oldOrdinaryConstructorAndReadOnlyCollectionsRemainAvailable() {
        val snapshot = RoomDiagnosticsSnapshot::class.java.getConstructor(*originalTypes)
            .newInstance(*originalArguments())
        assertNull(snapshot.writers)
        assertNull(snapshot.automation)
        assertEquals(room, snapshot.room)
        assertThrows(UnsupportedOperationException::class.java) { (snapshot.presentations as MutableList<*>).clear() }
    }

    @Test fun oldKotlinSyntheticDefaultConstructorStillDefaultsPresentations() {
        val marker = Class.forName("kotlin.jvm.internal.DefaultConstructorMarker")
        val constructor = RoomDiagnosticsSnapshot::class.java.getConstructor(*originalTypes, java.lang.Integer.TYPE, marker)
        assertTrue(constructor.isSynthetic)
        val arguments = originalArguments().apply { this[11] = null }
        val snapshot = constructor.newInstance(*arguments, 1 shl 11, null)
        assertTrue(snapshot.presentations.isEmpty())
        assertNull(snapshot.writers)
        assertNull(snapshot.automation)
    }

    @Test fun additionalDiagnosticsUseAnAdditiveConstructorWithOnlyReadOnlyGetters() {
        val plugins = mutableListOf<PluginRuntimeDiagnostic>()
        val writers = RoomWriterDiagnostic("teams", "settings", "members", "moderator")
        val automation = RoomAutomationDiagnostic(17, 2, true, 3, 4, 5, "SCOPE_EXECUTION_UNCERTAIN")
        val snapshot = RoomDiagnosticsSnapshot(room, "RUNNING", Instant.EPOCH, 1, null, plugins, emptyList(),
            emptyList(), emptyList(), emptyList(), emptyList(), emptyList(), writers, automation)
        assertSame(writers, snapshot.writers)
        assertSame(automation, snapshot.automation)
        assertEquals(17L, snapshot.automation!!.boundary)
        assertEquals("moderator", snapshot.writers!!.moderation)
        plugins += PluginRuntimeDiagnostic("later", true, true, false, "ACTIVE", emptyList(), emptyList(), emptyList())
        assertTrue(snapshot.plugins.isEmpty())
        assertTrue(RoomDiagnosticsSnapshot::class.java.methods.none { it.name == "setWriters" || it.name == "setAutomation" })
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
