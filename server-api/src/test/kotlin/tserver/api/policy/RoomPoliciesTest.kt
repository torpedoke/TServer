package tserver.api.policy

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test
import tserver.api.HostCapability
import tserver.api.UnsupportedCapabilityException
import java.time.Duration

class RoomPoliciesTest {
    @Test
    fun `gate domains are distinct and policy selection preserves sets`() {
        assertEquals(listOf(PolicyDomain.CONTROLLER, PolicyDomain.START_GATE,
            PolicyDomain.ADMISSION_GATE, PolicyDomain.AUTOMATIC_END, PolicyDomain.LOBBY_ACTION_GATE),
            PolicyDomain.entries.toList())
        assertEquals(4, PolicyDomain.LOBBY_ACTION_GATE.ordinal, "New domain is appended, not inserted")
        val first = PolicyId("example.plugin", "first")
        val second = PolicyId("example.plugin", "second")
        val selection = PolicySelection(startGates = setOf(first, second), admissionGates = setOf(second))
        assertEquals(2, selection.startGates.size)
        assertEquals(1, selection.admissionGates.size)
        // Existing plugin binaries use this exact JVM constructor and these copy/component signatures.
        PolicySelection::class.java.getConstructor(PolicyId::class.java, PolicyId::class.java,
            Set::class.java, Set::class.java)
        val original = PolicySelection(first, second, setOf(first, second), setOf(second))
        val (controller, automaticEnd, startGates, admissionGates) = original.copy()
        assertEquals(first, controller)
        assertEquals(second, automaticEnd)
        assertEquals(original.startGates, startGates)
        assertEquals(original.admissionGates, admissionGates)
        assertEquals(original, original.copy(controller, automaticEnd, startGates, admissionGates))
    }

    @Test
    fun `automatic end cannot propose open room or unbounded delay`() {
        assertThrows(IllegalArgumentException::class.java) {
            AutomaticEndDecision.Propose(AutomaticEndAction.RETURN_TO_LOBBY, Duration.ofHours(2), "end")
        }
    }

    @Test
    fun `unsupported policy registration is one capability error`() {
        val error = assertThrows(UnsupportedCapabilityException::class.java) {
            PluginPolicies.Unsupported.registerController("afk") { ControllerDecision.UseDefault }
        }
        assertEquals(HostCapability.POLICIES, error.capability)
        val lobby = assertThrows(UnsupportedCapabilityException::class.java) {
            PluginPolicies.Unsupported.registerLobbyActionGate("native") { GateDecision.Allow }
        }
        assertEquals(HostCapability.POLICIES, lobby.capability)
    }
}
