package tserver.runtime.command

import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import tserver.api.policy.*
import tserver.game.*

class AdminLobbyCommandsTest {
    @ParameterizedTest
    @ValueSource(strings = ["settings list", "settings set income 2", "player team #2 3", "player move #2 4",
        "player spectate #2", "player swap #2 #3", "ai add", "ai fill", "ai clear"])
    fun `console and controller are allowed but a regular player cannot obtain Server authority`(text: String) {
        for (sourceKind in listOf("console", "controller", "guest")) AdminCommandFixture().use { f ->
            val source = when (sourceKind) {
                "console" -> CommandSource.Console
                "controller" -> CommandSource.Player(f.host)
                else -> CommandSource.Player(f.guest)
            }
            val response = f.execute(text, source)
            if (sourceKind == "guest") {
                assertEquals(CommandStatus.DENIED, response.status, text)
                assertTrue(f.calls.isEmpty())
            } else {
                assertEquals(CommandStatus.SUCCESS, response.status, response.text)
                f.calls.forEach { assertEquals(if (sourceKind == "console") RoomActor.Server else RoomActor.Player(f.host), it.actor) }
            }
        }
    }

    @ParameterizedTest
    @ValueSource(strings = ["settings set income 2", "player team #2 3", "player move #2 4", "player spectate #2",
        "player swap #2 #3", "ai add", "ai fill", "ai clear"])
    fun `mutation commands reject running phase and stale generation before any engine call`(text: String) {
        AdminCommandFixture().use { f ->
            assertEquals(CommandStatus.ACCEPTED, f.commands.dispatcher.submit(text, f.invocation()).status)
            f.game.generation = MatchGeneration(2)
            f.commands.dispatcher.drain()
            assertEquals(CommandStatus.STALE, f.replies.single().status)
            assertTrue(f.calls.isEmpty())
        }
        AdminCommandFixture().use { f ->
            f.game.phase = EnginePhase.IN_MATCH
            assertEquals(CommandStatus.DENIED, f.execute(text).status)
            assertTrue(f.calls.isEmpty())
        }
    }

    @ParameterizedTest
    @ValueSource(strings = ["player team #2 3", "player move #2 4", "player spectate #2", "player swap #2 #3"])
    fun `queued target is an exact incarnation not whichever person now uses the slot`(text: String) {
        for (change in listOf("id", "join", "slot", "type", "disconnect")) AdminCommandFixture().use { f ->
            assertEquals(CommandStatus.ACCEPTED, f.commands.dispatcher.submit(text, f.invocation()).status)
            f.replace(f.guest) { when (change) {
                "id" -> it.copy(id = PlayerId("replacement"))
                "join" -> it.copy(joinSequence = 20)
                "slot" -> it.copy(slot = 4)
                "type" -> it.copy(ai = true, remoteHuman = false)
                else -> it.copy(connected = false)
            } }
            f.commands.dispatcher.drain()
            assertEquals(CommandStatus.STALE, f.replies.single().status, change + ":" + f.replies.single().text)
            assertTrue(f.calls.isEmpty(), change)
        }
    }

    @Test
    fun `both swap targets retain exact original identity through admission and final engine validation`() {
        for (targetKind in listOf("first", "second")) AdminCommandFixture().use { f ->
            assertEquals(CommandStatus.ACCEPTED, f.commands.dispatcher.submit("player swap #2 #3", f.invocation()).status)
            val target = if (targetKind == "first") f.guest else f.ai
            f.replace(target) { it.copy(joinSequence = 40) }
            f.commands.dispatcher.drain()
            assertEquals(CommandStatus.STALE, f.replies.single().status)
            assertTrue(f.calls.isEmpty())
        }
        AdminCommandFixture().use { f ->
            assertEquals(CommandStatus.SUCCESS, f.execute("player swap #2 #3").status)
            assertEquals(LobbyAction.SwapPlayers(LobbyMemberReference(f.guest, 2, 1), LobbyMemberReference(f.ai, 3, 2)), f.calls.single().action)
        }
    }

    @Test
    fun `number parser uses join sequence while human team and slot values are one based`() {
        AdminCommandFixture().use { f ->
            f.replace(f.guest) { it.copy(joinSequence = 92) }
            assertEquals(CommandStatus.INVALID_ARGUMENT, f.execute("player team #2 1").status)
            val teamReply = f.execute("player team #92 3")
            assertEquals(CommandStatus.SUCCESS, teamReply.status)
            assertEquals(LobbyAction.SetTeam(f.guest, LobbyTeam.Fixed(2), expectedSlot = 1, expectedJoinSequence = 92), f.calls.single().action)
            assertTrue(teamReply.text.contains("teammode off"))
            assertEquals(CommandStatus.SUCCESS, f.execute("player move #92 4").status)
            val move = f.calls.last().action as LobbyAction.MovePlayer
            assertEquals(LobbyPosition.Slot(3), move.position)
            assertEquals(92L, move.expectedJoinSequence)
            assertFalse(move.allowSwap)
            assertEquals(CommandStatus.SUCCESS, f.execute("player team #92 auto").status)
            assertEquals(LobbyTeam.Auto, (f.calls.last().action as LobbyAction.SetTeam).team)
            assertFalse(f.calls.any { it.action is LobbyAction.UpdateSettings }, "Must not silently disable team mode or fixedTeams")
        }
    }

    @Test
    fun `move never implicitly swaps an unmentioned occupant and rejects unknown capacity`() {
        AdminCommandFixture().use { f ->
            assertEquals(CommandStatus.INVALID_ARGUMENT, f.execute("player move #2 3").status)
            assertEquals(CommandStatus.INVALID_ARGUMENT, f.execute("player move #2 11").status)
            assertTrue(f.calls.isEmpty())
            f.rules = f.rules!!.copy(capacity = null)
            assertEquals(CommandStatus.FAILED, f.execute("player move #2 4").status)
            assertTrue(f.calls.isEmpty())
        }
    }

    @ParameterizedTest
    @ValueSource(strings = ["player team", "player team 0 1", "player team #0 1", "player team ##2 1",
        "player team 9223372036854775808 1", "player team #2 0", "player team #2 101", "player team #2 -3",
        "player move #2 0", "player move #2 1025", "player spectate #99", "player swap #2 #2", "player swap #2",
        "player swap #2 #3 extra", "settings set map a.tmx", "settings set unknown true"])
    fun `invalid command values do not write`(text: String) {
        AdminCommandFixture().use { f ->
            assertEquals(CommandStatus.INVALID_ARGUMENT, f.execute(text).status, text)
            assertTrue(f.calls.isEmpty())
        }
    }

    @Test
    fun settingsResetIsNotRegisteredAndDoesNotInventDefaultConfiguration() {
        AdminCommandFixture().use { f ->
            val response = f.execute("settings reset")
            assertEquals(CommandStatus.UNKNOWN_COMMAND, response.status)
            assertTrue(f.calls.isEmpty())
            assertTrue(f.execute("settings list").text.contains("不提供 settings reset"))
        }
    }

    @Test
    fun `unknown and contradictory member types never become human or AI write targets`() {
        for (mutation in listOf<(PlayerView) -> PlayerView>({ it.copy(ai = null) }, { it.copy(remoteHuman = true, ai = true) })) {
            AdminCommandFixture().use { f ->
                f.replace(f.guest, mutation)
                assertEquals(CommandStatus.INVALID_ARGUMENT, f.execute("player team #2 3").status)
                assertEquals(CommandStatus.INVALID_ARGUMENT, f.execute("player swap #2 #3").status)
                assertTrue(f.calls.isEmpty())
            }
        }
    }

    @Test
    fun `controller authority is rechecked after queueing`() {
        AdminCommandFixture().use { f ->
            assertEquals(CommandStatus.ACCEPTED,
                f.commands.dispatcher.submit("player team #2 3", f.invocation(CommandSource.Player(f.host))).status)
            f.game.controller = f.guest
            f.commands.dispatcher.drain()
            assertEquals(CommandStatus.DENIED, f.replies.single().status)
            assertTrue(f.calls.isEmpty())
        }
    }

    @Test
    fun `trusted console and player commands retain policy provenance and cannot bypass a deny`() {
        for (fromConsole in listOf(true, false)) AdminCommandFixture().use { f ->
            var facts: LobbyActionFacts? = null
            f.select { facts = it; GateDecision.Deny(GateReason.POLICY) }
            val response = f.execute("settings set roomlock true", if (fromConsole) CommandSource.Console else CommandSource.Player(f.host))
            assertEquals(CommandStatus.FAILED, response.status, response.text)
            assertFalse(response.text.contains("UNKNOWN"), response.text)
            assertEquals(if (fromConsole) LobbyActionSource.TRUSTED_HOST else LobbyActionSource.PLAYER, facts!!.source)
            assertEquals(true, (facts!!.request as LobbyActionIntent.UpdateSettings).patch.roomLocked)
            assertTrue(f.calls.isEmpty())
        }
    }

    @Test
    fun `final engine guard rejects an arrival after a policy allowed the command`() {
        AdminCommandFixture().use { f ->
            f.select { GateDecision.Allow }
            f.beforeCommit = { f.replace(f.ai) { it.copy(joinSequence = 15) } }
            val response = f.execute("player swap #2 #3")
            assertEquals(CommandStatus.FAILED, response.status)
            assertTrue(response.text.contains("STALE_FACTS"), response.text)
            assertTrue(f.calls.isEmpty())
            assertEquals(1, f.guarded.size)
        }
    }
}
