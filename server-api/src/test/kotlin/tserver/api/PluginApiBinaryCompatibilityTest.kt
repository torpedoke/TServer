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

/**
 * API 6 是一次有意的基线断裂：自动结束 facts/operation 新增字段，MATCH_RESULT 显式迁为 MATCH_DISPOSAL。
 * API 7/8 只兼容新增，保留 API 6 构造器与枚举；API 5 仍在支持范围之外。
 * 这里固定住基线事实，避免有人再次把「保留旧签名」当成兼容手段加回来。
 */
class PluginApiBinaryCompatibilityTest {
    @Test
    fun `api eleven retains the version six baseline`() {
        assertEquals(11, PluginApiLevel.CURRENT)
        assertEquals(6, PluginApiLevel.MINIMUM)
    }

    @Test
    fun `automation execution batches detach results and default implementations preserve old entry points`() {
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
    fun `room view snapshot retains its pre-lock six argument constructor`() {
        val constructor = RoomViewSnapshot::class.java.getConstructor(
            MessageScope::class.java,
            Long::class.javaPrimitiveType,
            Long::class.javaObjectType,
            List::class.java,
            MatchRef::class.java,
            MatchRoster::class.java,
        )
        val instance = constructor.newInstance(*arrayOf<Any?>(
            MessageScope("s", "i", 1, RoomPhase.LOBBY),
            1L,
            null,
            emptyList<ConnectionView>(),
            null,
            null,
        )) as RoomViewSnapshot
        assertNull(instance.teamsLocked)
    }
}
