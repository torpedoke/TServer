package tserver.runtime.command

import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import tserver.api.*
import tserver.game.*
import tserver.runtime.FakeGame
import tserver.runtime.GameSession

class PlayerInputObservationTest {
    private class Fixture : AutoCloseable {
        val id=PlayerId("human")
        val game=FakeGame().apply {
            phase=EnginePhase.LOBBY
            players=listOf(PlayerView(id,generation,0,true,true,1,name="Player",ai=false,
                authenticatedAccount=AuthenticatedPlayerAccount("account","host","subject")))
        }
        val commands=SessionCommands(GameSession(game.ports()))
        fun input(raw: String,dispatch: Boolean=false,text: String="")=PlayerTextCommand(id,SessionId("fake"),game.generation,text,raw,dispatch)
        override fun close()=commands.close()
    }
    @Test fun rawBlankUnknownAndOrdinaryInputsAreObservedWithoutBecomingCommands() {
        Fixture().use { f ->
            val seen=mutableListOf<PlayerCommandInput>();var calls=0
            val plugin=f.commands.pluginCommands("probe") { true }
            plugin.observePlayerInput { seen+=it }
            plugin.register(PluginCommand("y","confirm",CommandAccess.EVERYONE,setOf(RoomPhase.LOBBY)),PluginCommandHandler {
                calls++;CommandResponse(ReplyStatus.SUCCESS,"")
            })
            for(raw in listOf("", " ", "hello", ".unknown", ".y ")) f.commands.submitPlayer(f.input(raw,text="y"))
            f.commands.dispatcher.drain()
            assertEquals(listOf("", " ", "hello", ".unknown", ".y "),seen.map { it.rawText })
            assertEquals(0,calls);assertEquals(5,seen.map { it.sequence }.distinct().size)
            assertTrue(seen.all { it.actor.authenticatedAccount?.accountId=="account" && it.actor.target!=null })
        }
    }
    @Test fun commandInvocationKeepsExactRawTextAndTheSameObservationSequence() {
        Fixture().use { f ->
            val seen=mutableListOf<PlayerCommandInput>();var raw: String?=null;var sequence: Long?=null
            val plugin=f.commands.pluginCommands("probe") { true };plugin.observePlayerInput { seen+=it }
            plugin.register(PluginCommand("y","confirm",CommandAccess.EVERYONE,setOf(RoomPhase.LOBBY)),PluginCommandHandler {
                raw=it.rawText;sequence=it.inputSequence;CommandResponse(ReplyStatus.SUCCESS,"")
            })
            f.commands.submitPlayer(f.input(".y ",true,"y"));f.commands.dispatcher.drain()
            assertEquals(".y ",raw);assertEquals(seen.single().sequence,sequence)
        }
    }
    @Test fun unauthenticatedInputKeepsRealActorAndTargetWithoutInferringAnAccount() {
        Fixture().use { f ->
            val player = f.game.players.single().copy(authenticatedAccount = null,
                clientFingerprint = "claimed-fingerprint", participantId = MatchParticipantId("participant"),
                team = LobbyTeam.Fixed(2))
            f.game.players = listOf(player)
            f.game.controller = player.id
            val seen = mutableListOf<PlayerCommandInput>()
            f.commands.pluginCommands("probe") { true }.observePlayerInput { seen += it }
            f.commands.submitPlayer(f.input(" hello "))
            val event = seen.single()
            assertNull(event.actor.authenticatedAccount)
            assertEquals(player.id.value, event.actor.playerId)
            assertEquals(player.name, event.actor.name)
            assertEquals(player.slot, event.actor.slot)
            assertEquals(2, event.actor.team)
            assertTrue(event.actor.controller)
            assertEquals("participant", event.actor.participantId)
            assertEquals("claimed-fingerprint", event.actor.clientFingerprint)
            assertEquals(MessageTarget("fake", f.game.messageInstanceId, player.id.value), event.actor.target)
            assertEquals(" hello ", event.rawText)
        }
    }

    @Test fun staleNonHumanDisconnectedAndMissingTargetsDoNotPublishInputs() {
        Fixture().use { f ->
            f.game.players = f.game.players.map { it.copy(authenticatedAccount = null) }
            val player = f.game.players.single()
            val seen = mutableListOf<PlayerCommandInput>()
            f.commands.pluginCommands("probe") { true }.observePlayerInput { seen += it }
            f.commands.submitPlayer(f.input("old room").copy(sessionId = SessionId("other")))
            val oldInput = f.input("old generation")
            f.game.generation = MatchGeneration(f.game.generation.value + 1)
            f.commands.submitPlayer(oldInput)
            for (invalid in listOf(player.copy(ai = true), player.copy(remoteHuman = false),
                player.copy(connected = false))) {
                f.game.players = listOf(invalid.copy(generation = f.game.generation))
                f.commands.submitPlayer(f.input("invalid player"))
            }
            f.game.players = listOf(player.copy(generation = f.game.generation))
            f.game.players = listOf(player, player).map { it.copy(generation = f.game.generation) }
            f.commands.submitPlayer(f.input("ambiguous player"))
            f.game.players = listOf(player.copy(generation = f.game.generation))
            val target = MessageConnectionRef(SessionId("fake"), f.game.messageInstanceId, f.id)
            f.game.messageRecipientsOverride = listOf(target, target)
            f.commands.submitPlayer(f.input("ambiguous target"))
            f.game.messageRecipientsOverride = emptyList()
            f.commands.submitPlayer(f.input("missing target"))
            f.game.players = emptyList()
            f.commands.submitPlayer(f.input("missing player"))
            assertTrue(seen.isEmpty())
            f.game.players = listOf(player.copy(generation = f.game.generation))
            f.game.messageRecipientsOverride = null
            f.commands.submitPlayer(f.input("current"))
            assertEquals("current", seen.single().rawText)
            assertNull(seen.single().actor.authenticatedAccount)
        }
    }

    @Test fun leaseRevocationUnsubscriptionAndObserverErrorsAreIsolated() {
        Fixture().use { f ->
            f.game.players = f.game.players.map { it.copy(authenticatedAccount = null) }
            var active=true;var calls=0
            val plugin=f.commands.pluginCommands("probe") { active }
            plugin.observePlayerInput { throw IllegalStateException("test observer") }
            val registration=plugin.observePlayerInput { calls++ }
            f.commands.submitPlayer(f.input("hello"));assertEquals(1,calls)
            active=false;f.commands.submitPlayer(f.input("hello"));assertEquals(1,calls)
            active=true;registration.close();f.commands.submitPlayer(f.input("hello"));assertEquals(1,calls)
        }
    }

    @Test fun unauthenticatedUnknownCommandAndOrdinaryChatAreObservedInOrder() {
        Fixture().use { f ->
            f.game.players = f.game.players.map { it.copy(authenticatedAccount = null) }
            val seen = mutableListOf<PlayerCommandInput>()
            var calls = 0
            val plugin = f.commands.pluginCommands("probe") { true }
            plugin.observePlayerInput { seen += it }
            plugin.register(PluginCommand("y", "confirm", CommandAccess.EVERYONE, setOf(RoomPhase.LOBBY)),
                PluginCommandHandler {
                    calls++
                    assertNull(it.actor!!.authenticatedAccount)
                    assertEquals(seen.last().sequence, it.inputSequence)
                    assertEquals(".y ", it.rawText)
                    CommandResponse(ReplyStatus.SUCCESS, "")
                })
            f.commands.submitPlayer(f.input(" hello ", text = "y"))
            val unknown = f.commands.submitPlayer(f.input(".unknown", true, "unknown"))
            assertEquals(CommandStatus.UNKNOWN_COMMAND, unknown.status)
            f.commands.submitPlayer(f.input(".y ", true, "y"))
            assertEquals(0, calls, "Observation must precede deferred command execution")
            f.commands.dispatcher.drain()
            assertEquals(1, calls)
            assertEquals(listOf(" hello ", ".unknown", ".y "), seen.map { it.rawText })
            assertTrue(seen.all { it.actor.authenticatedAccount == null && it.actor.target != null })
            assertEquals(listOf(1L, 2L, 3L), seen.map { it.sequence })
        }
    }

    @Test fun boundedRawInputPreservesHistoryGapAndSequenceWithoutAnAccount() {
        Fixture().use { f ->
            f.game.players = f.game.players.map { it.copy(authenticatedAccount = null) }
            val seen = mutableListOf<PlayerCommandInput>()
            f.commands.pluginCommands("probe") { true }.observePlayerInput { seen += it }
            f.commands.submitPlayer(f.input("x".repeat(1024)))
            f.commands.submitPlayer(f.input("x".repeat(1025)))
            f.commands.submitPlayer(f.input("").copy(historyComplete = false))
            f.commands.submitPlayer(f.input("after gap"))
            assertEquals(listOf("x".repeat(1024), "", "after gap"), seen.map { it.rawText })
            assertEquals(listOf(1L, 3L, 4L), seen.map { it.sequence })
            assertEquals(listOf(true, false, true), seen.map { it.historyComplete })
        }
    }

    @Test fun capturedSubmissionAlsoObservesUnauthenticatedInputs() {
        Fixture().use { f ->
            f.game.players = f.game.players.map { it.copy(authenticatedAccount = null) }
            val seen = mutableListOf<PlayerCommandInput>()
            f.commands.pluginCommands("probe") { true }.observePlayerInput { seen += it }
            val boundary = f.commands.dispatcher.captureBoundary()
            f.commands.submitPlayer(f.input("ordinary").copy(historyComplete = false), boundary)
            f.commands.submitPlayer(f.input(".unknown", true, "unknown"), boundary)
            assertEquals(listOf("ordinary", ".unknown"), seen.map { it.rawText })
            assertFalse(seen.first().historyComplete)
            assertTrue(seen.all { it.actor.authenticatedAccount == null })
        }
    }

    @Test fun closingObserversOrTheirLeaseDuringCallbackSuppressesCapturedFollowers() {
        Fixture().use { f ->
            f.game.players = f.game.players.map { it.copy(authenticatedAccount = null) }
            var active = true
            var calls = 0
            lateinit var removed: Registration
            val plugin = f.commands.pluginCommands("probe") { active }
            plugin.observePlayerInput {
                removed.close()
                active = false
            }
            removed = plugin.observePlayerInput { calls++ }
            f.commands.pluginCommands("other") { active }.observePlayerInput { calls++ }
            f.commands.submitPlayer(f.input("close in callback"))
            assertEquals(0, calls)
        }
    }

    @Test fun closingCommandsDuringCallbackSuppressesRemainingAndFutureObservers() {
        Fixture().use { f ->
            f.game.players = f.game.players.map { it.copy(authenticatedAccount = null) }
            var calls = 0
            val plugin = f.commands.pluginCommands("probe") { true }
            plugin.observePlayerInput { f.commands.close() }
            plugin.observePlayerInput { calls++ }
            f.commands.submitPlayer(f.input("close in callback"))
            f.commands.submitPlayer(f.input("after close"))
            assertEquals(0, calls)
        }
    }

    @Test fun observerRegistrationsRemainBoundedAndClosedSlotsCanBeReused() {
        Fixture().use { f ->
            val plugin = f.commands.pluginCommands("probe") { true }
            val registrations = List(8) { plugin.observePlayerInput { } }
            assertThrows(IllegalArgumentException::class.java) { plugin.observePlayerInput { } }
            registrations.first().close()
            plugin.observePlayerInput { }
            for (owner in 1..15) {
                val other = f.commands.pluginCommands("probe-$owner") { true }
                repeat(8) { other.observePlayerInput { } }
            }
            val overflow = f.commands.pluginCommands("overflow") { true }
            assertThrows(IllegalArgumentException::class.java) { overflow.observePlayerInput { } }
            registrations.last().close()
            overflow.observePlayerInput { }
        }
    }
}
