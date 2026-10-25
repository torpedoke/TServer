package tserver.headless.official115

import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import tserver.game.LobbyPosition
import tserver.game.LobbyTeam

class Official115MemberCommandsTest {
    @Test
    fun `management wire values map separately from standalone team values`() {
        assertEquals(Official115MemberCommands.Parsed(0, LobbyPosition.Slot(7), LobbyTeam.Auto),
            Official115MemberCommands.parse("move", "1 8 -1"))
        assertEquals(Official115MemberCommands.Parsed(1, LobbyPosition.Slot(2)),
            Official115MemberCommands.parse("move", "2   3"))
        assertEquals(LobbyTeam.Fixed(6), Official115MemberCommands.parse("move", "1 2 6")!!.team)
        assertEquals(LobbyTeam.Fixed(5), Official115MemberCommands.parse("team", "1 6")!!.team)
        assertEquals(LobbyTeam.Auto, Official115MemberCommands.parse("team", "1 -1")!!.team)
        assertEquals(LobbyPosition.Spectator, Official115MemberCommands.parse("move", "1 -2 -1")!!.position)
        assertEquals(LobbyPosition.Spectator, Official115MemberCommands.parse("move", "1 -2")!!.position)
    }

    @Test
    fun `every invalid parameter missing extra zero negative and overflowing input is rejected`() {
        for (bad in listOf("x", "0", "-3", "2147483648", "1.5")) {
            assertNull(Official115MemberCommands.parse("move", "$bad 2 -1"))
            assertNull(Official115MemberCommands.parse("move", "1 $bad -1"))
            assertNull(Official115MemberCommands.parse("move", "1 2 $bad"))
            assertNull(Official115MemberCommands.parse("team", "$bad 2"))
            assertNull(Official115MemberCommands.parse("team", "1 $bad"))
        }
        for (args in listOf("", "1", "1 2 3 4", "1 -1", "1 -2 2", "1 2 100")) {
            assertNull(Official115MemberCommands.parse("move", args))
        }
        assertNull(Official115MemberCommands.parse("team", "1 2 3"))
        assertNull(Official115MemberCommands.parse("team", "1 100"))
        assertNull(Official115MemberCommands.parse("self_move", "1 2"))
        assertNull(Official115MemberCommands.parse("self_team", "1"))
        assertNull(Official115MemberCommands.parse("move", "1 ".repeat(600)))
    }
}
