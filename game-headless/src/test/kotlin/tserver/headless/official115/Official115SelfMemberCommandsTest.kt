package tserver.headless.official115

import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import tserver.game.LobbyPosition
import tserver.game.LobbyTeam
import tserver.headless.official115.Official115SelfMemberCommands.Result
import tserver.headless.official115.Official115SelfMemberCommands.Failure

class Official115SelfMemberCommandsTest {
    @Test fun `self move is one based and optional team is not decremented`() {
        assertEquals(Result.Parsed.Move(LobbyPosition.Slot(0), null), parse("self_move", "1"))
        assertEquals(Result.Parsed.Move(LobbyPosition.Slot(7), LobbyTeam.Auto), parse("self_move", "8 -1"))
        assertEquals(Result.Parsed.Move(LobbyPosition.Slot(2), LobbyTeam.Fixed(6)), parse("self_move", "  3  6  "))
        assertEquals(Result.Parsed.Move(LobbyPosition.Slot(1), LobbyTeam.Fixed(99)), parse("self_move", "2 99"))
        // The parser does not invent a ten-slot capacity; the authoritative executor checks it.
        assertEquals(Result.Parsed.Move(LobbyPosition.Slot(15), null), parse("self_move", "16"))
    }

    @Test fun `self team uses auto sentinel and distinct fixed group mapping`() {
        assertEquals(Result.Parsed.SetTeam(LobbyTeam.Auto), parse("self_team", "-1"))
        assertEquals(Result.Parsed.SetTeam(LobbyTeam.Fixed(0)), parse("self_team", "1"))
        assertEquals(Result.Parsed.SetTeam(LobbyTeam.Fixed(5)), parse("self_team", "6"))
        assertEquals(Result.Parsed.SetTeam(LobbyTeam.Fixed(98)), parse("self_team", "99"))
    }

    @Test fun `spectator accepts valid optional groups but overrides them as official does`() {
        for (args in listOf("-2", "-2 -1", "-2 1", "-2 99")) {
            assertEquals(Result.Parsed.Move(LobbyPosition.Spectator, null), parse("self_move", args), args)
        }
        for (args in listOf("-2 0", "-2 -2", "-2 100")) {
            assertEquals(Result.Rejected(Failure.INVALID_TEAM), parse("self_move", args), args)
        }
    }

    @Test fun `each malformed recognized request has a privacy safe code and never falls through`() {
        for (name in listOf("self_move", "self_team")) {
            for (args in listOf("", " ", "1 2 3", "1\n2\n3")) {
                assertEquals(Result.Rejected(Failure.ARGUMENT_COUNT), parse(name, args), "$name/$args")
            }
            for (args in listOf("x", "2147483648", "-2147483649", "1.5", "1\u0000")) {
                assertEquals(Result.Rejected(Failure.INVALID_INTEGER), parse(name, args))
            }
            assertEquals(Result.Rejected(Failure.ARGUMENT_TOO_LONG), parse(name, "1".repeat(1025)))
        }
        for (args in listOf("0", "-1", "-3", "-2147483648")) {
            assertEquals(Result.Rejected(Failure.INVALID_POSITION), parse("self_move", args))
        }
        for (args in listOf("0", "-2", "-3", "100", "2147483647")) {
            assertEquals(Result.Rejected(Failure.INVALID_TEAM), parse("self_team", args))
        }
        for (args in listOf("1 0", "1 -2", "1 100")) {
            assertEquals(Result.Rejected(Failure.INVALID_TEAM), parse("self_move", args))
        }
        assertEquals(Result.Rejected(Failure.INVALID_INTEGER), parse("self_move", "1 2147483648"))
        assertEquals(Result.Rejected(Failure.ARGUMENT_COUNT), parse("self_team", "1 -1"))
    }

    @Test fun `only self names are consumed and no caller chosen actor can be encoded`() {
        for (name in listOf("move", "team", "start", "SELF_MOVE", "self_move_extra")) {
            assertSame(Result.NotHandled, parse(name, "1 2"))
        }
        // A management-shaped third token cannot smuggle a different source identity.
        assertEquals(Result.Rejected(Failure.ARGUMENT_COUNT), parse("self_move", "2 8 -1"))
        assertEquals(Result.Rejected(Failure.ARGUMENT_COUNT), parse("self_team", "2 6"))
    }

    private fun parse(name: String, args: String) = Official115SelfMemberCommands.parse(name, args)
}
