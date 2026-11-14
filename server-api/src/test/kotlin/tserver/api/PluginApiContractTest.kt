package tserver.api

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test
import java.lang.reflect.Constructor
import tserver.api.room.RoomViewSnapshot
import tserver.api.room.ConnectionView
import tserver.api.match.MatchRef
import tserver.api.room.MatchRoster

/** Current development contract: older binary baselines are rejected by the host, not bridged. */
class PluginApiContractTest {
    @Test
    fun `development plugins target only the current baseline`() {
        assertEquals(27, PluginApiLevel.CURRENT)
        assertEquals(PluginApiLevel.CURRENT, PluginApiLevel.MINIMUM)
    }

    @Test
    fun `automation execution batches detach results and unsupported capability stays explicit`() {
        val results = mutableListOf(AutomationExecutionResult(1, 1, MessageScope("s", "i", 1, RoomPhase.LOBBY),
            AutomationOperationKind.SET_TEAM, AutomationExecutionState.CONFIRMED, "LOBBY_EFFECT_OBSERVED"))
        val batch = AutomationExecutionBatch(results)
        results.clear()
        assertEquals(1, batch.results.size)
        assertThrows(UnsupportedOperationException::class.java) { (batch.results as MutableList).clear() }
        assertEquals(false, PluginRoomAutomation.Unsupported.drainExecutions().supported)
    }

    @Test
    fun `unsupported capabilities expose stable ids`() {
        val exception = UnsupportedCapabilityException(HostCapability.POLICIES)
        assertEquals("core.room.policies", exception.capabilityId)
        assertEquals("core.messages", HostCapability.MESSAGES.id)
        assertEquals("core.commands", HostCapability.COMMANDS.id)
        assertEquals("core.server", HostCapability.SERVER.id)
    }

    @Test
    fun `RoomMember has exactly one constructor carrying every field`() {
        // Kotlin 会为带默认值的参数额外合成一个带 DefaultConstructorMarker 的构造器，它不算契约面。
        val constructors = RoomMember::class.java.declaredConstructors.filterNot(Constructor<*>::isSynthetic)
        assertEquals(1, constructors.size, constructors.map(Constructor<*>::toGenericString).toString())
        val parameters = constructors.single().parameterTypes
        assertEquals(
            listOf(
                MessageTarget::class.java,
                String::class.java,
                Int::class.javaPrimitiveType,
                Int::class.javaObjectType,
                Boolean::class.javaPrimitiveType,
                String::class.java,
                String::class.java,
                AuthenticatedAccount::class.java,
            ),
            parameters.toList(),
        )
    }

    @Test
    fun `MatchStarted has exactly one constructor carrying every field`() {
        val constructors = RoomEvent.MatchStarted::class.java.declaredConstructors.filterNot(Constructor<*>::isSynthetic)
        assertEquals(1, constructors.size, constructors.map(Constructor<*>::toGenericString).toString())
        assertEquals(
            listOf(MessageScope::class.java, Long::class.javaPrimitiveType, List::class.java),
            constructors.single().parameterTypes.toList(),
        )
    }

    @Test
    fun `removed legacy constructors are gone rather than retained`() {
        assertThrows(NoSuchMethodException::class.java) {
            RoomMember::class.java.getConstructor(
                MessageTarget::class.java,
                String::class.java,
                Int::class.javaPrimitiveType,
                Int::class.javaObjectType,
                Boolean::class.javaPrimitiveType,
            )
        }
        assertThrows(NoSuchMethodException::class.java) {
            RoomEvent.MatchStarted::class.java.getConstructor(
                MessageScope::class.java,
                Long::class.javaPrimitiveType,
            )
        }
    }

    @Test
    fun `optional fields keep their defaults for source callers`() {
        val scope = MessageScope("s", "i", 3, RoomPhase.IN_MATCH)
        val member = RoomMember(MessageTarget("s", "i", "p"), "alice", 0, null, false)
        assertNull(member.participantId)
        assertNull(member.clientFingerprint)

        val started = RoomEvent.MatchStarted(scope, 1L)
        assertEquals(0, started.players.size)

        val full = RoomMember(MessageTarget("s", "i", "p"), "alice", 0, null, false, "participant-1", "client-1")
        assertEquals("participant-1", full.participantId)
        assertEquals("client-1", full.clientFingerprint)
    }

    @Test
    fun `room view snapshot has one current constructor and detached optional facts`() {
        val constructors = RoomViewSnapshot::class.java.declaredConstructors.filterNot(Constructor<*>::isSynthetic)
        assertEquals(1, constructors.size)
        assertEquals(7, constructors.single().parameterCount)
        assertThrows(NoSuchMethodException::class.java) {
            RoomViewSnapshot::class.java.getConstructor(MessageScope::class.java,
                Long::class.javaPrimitiveType, Long::class.javaObjectType,
                List::class.java, MatchRef::class.java, MatchRoster::class.java)
        }
        val connections = mutableListOf<ConnectionView>()
        val defaulted = RoomViewSnapshot(MessageScope("s", "i", 1, RoomPhase.LOBBY), 1L, null,
            connections, null, null)
        assertNull(defaulted.teamsLocked)
        assertThrows(UnsupportedOperationException::class.java) {
            (defaulted.connections as MutableList<ConnectionView>).clear()
        }
        val locked = RoomViewSnapshot(defaulted.scope, 2L, null, emptyList(), null, null, teamsLocked = true)
        assertEquals(true, locked.teamsLocked)
    }
}
