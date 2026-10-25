package tserver.headless.official115

import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test

class Official115MatchOutcomesTest {
    private val outcomes = Official115MatchOutcomes(OutcomeTestPlayer::class.java)

    @Test
    fun `shared control is not defeat even when original p returns true`() {
        val player = OutcomeTestPlayer().apply { I = true; J = true }
        assertTrue(player.p())
        val state = outcomes.read(player, 123)
        assertTrue(state.sharedControlManual)
        assertTrue(state.sharedControlAutomatic)
        assertFalse(state.defeatedByTech)
        assertFalse(state.wipedOut)
        assertFalse(state.victory)
        assertEquals(123L, state.sampledTick)
    }

    @Test
    fun `surrender and victory announcement are independent`() {
        val player = OutcomeTestPlayer().apply { E = true }
        val surrendered = outcomes.read(player)
        assertTrue(surrendered.surrendered)
        assertFalse(surrendered.victory)
        assertFalse(surrendered.wipedOut)
        player.E = false
        player.H = true
        val victorious = outcomes.read(player)
        assertTrue(victorious.victory)
        assertFalse(victorious.surrendered)
    }

    @Test
    fun `tech defeat and wipe read F and G independently`() {
        val player = OutcomeTestPlayer().apply { F = true }
        assertTrue(outcomes.read(player).defeatedByTech)
        assertFalse(outcomes.read(player).wipedOut)
        player.F = false
        player.G = true
        assertFalse(outcomes.read(player).defeatedByTech)
        assertTrue(outcomes.read(player).wipedOut)
    }
}

/** 保留旧绑定误读的成员，防止只测到「存在同名 boolean」而漏掉语义串位。 */
class OutcomeTestPlayer {
    @JvmField var E = false
    @JvmField var F = false
    @JvmField var G = false
    @JvmField var H = false
    @JvmField var I = false
    @JvmField var J = false
    fun p(): Boolean = I || J

    companion object {
        @JvmStatic fun b(include: Boolean): List<OutcomeTestPlayer> = emptyList()
    }
}
