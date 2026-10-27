package tserver.api

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test

/**
 * 二进制兼容门禁：已发布的插件 JAR 是按旧构造签名编译的，Kotlin 不会为
 * 「新增带默认值的参数」保留旧的 JVM 构造器。这里用反射固定住旧签名，
 * 避免只加默认真参数后悄悄打断旧插件。
 */
class PluginApiBinaryCompatibilityTest {
    @Test
    fun `RoomMember keeps the five argument constructor`() {
        val constructor = RoomMember::class.java.getConstructor(
            MessageTarget::class.java,
            String::class.java,
            Int::class.javaPrimitiveType,
            Int::class.javaObjectType,
            Boolean::class.javaPrimitiveType,
        )
        val target = MessageTarget("s", "i", "p")
        val member = constructor.newInstance(target, "alice", 1, 2, true)
        assertEquals("alice", member.name)
        assertEquals(1, member.slot)
        assertEquals(2, member.team)
        assertEquals(true, member.controller)
        assertNull(member.participantId)
    }

    @Test
    fun `MatchStarted keeps the two argument constructor`() {
        val constructor = RoomEvent.MatchStarted::class.java.getConstructor(
            MessageScope::class.java,
            Long::class.javaPrimitiveType,
        )
        val scope = MessageScope("s", "i", 3, RoomPhase.IN_MATCH)
        val started = constructor.newInstance(scope, 7L)
        assertEquals(7L, started.number)
        assertNotNull(started.players)
        assertEquals(0, started.players.size)
    }

    @Test
    fun `RoomMember keeps the six argument constructor`() {
        val constructor = RoomMember::class.java.getConstructor(
            MessageTarget::class.java,
            String::class.java,
            Int::class.javaPrimitiveType,
            Int::class.javaObjectType,
            Boolean::class.javaPrimitiveType,
            String::class.java,
        )
        val member = constructor.newInstance(MessageTarget("s", "i", "p"), "alice", 0, null, false, "participant-1")
        assertEquals("participant-1", member.participantId)
        assertNull(member.clientFingerprint)
    }

    @Test
    fun `new optional fields stay additive`() {
        val scope = MessageScope("s", "i", 3, RoomPhase.IN_MATCH)
        val member = RoomMember(MessageTarget("s", "i", "p"), "alice", 0, null, false, "participant-1")
        assertEquals("participant-1", member.participantId)
        val started = RoomEvent.MatchStarted(scope, 1L, listOf(member))
        assertEquals(listOf(member), started.players)
    }
}
