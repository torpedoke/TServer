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
        assertEquals(4, PolicyDomain.entries.size)
        val first = PolicyId("example.plugin", "first")
        val second = PolicyId("example.plugin", "second")
        val selection = PolicySelection(startGates = setOf(first, second), admissionGates = setOf(second))
        assertEquals(2, selection.startGates.size)
        assertEquals(1, selection.admissionGates.size)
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
    }
}
