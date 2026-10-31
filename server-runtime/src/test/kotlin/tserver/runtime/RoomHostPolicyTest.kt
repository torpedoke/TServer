package tserver.runtime

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test
import tserver.game.EnginePhase
import tserver.game.MatchGeneration
import tserver.game.OperationResult
import tserver.game.PlayerId
import tserver.game.PlayerView
import tserver.game.RejectReason
import tserver.game.ControllerStartRequest

class RoomHostPolicyTest {
    private fun player(id: String, order: Long, slot: Int = 0, human: Boolean = true, connected: Boolean = true) =
        PlayerView(PlayerId(id), MatchGeneration(1), slot, connected, human, order)

    @Test
    fun `no host mode revokes an existing controller and rejects player start`() {
        val fake = FakeGame().apply {
            phase = EnginePhase.LOBBY
            players = listOf(player("first", 1), player("second", 2))
        }
        GameSession(fake.ports()).refreshRoomController()
        assertEquals(PlayerId("first"), fake.controller)
        val session = GameSession(fake.ports(), hostPolicy = RoomHostPolicyMode.NONE.createPolicy())
        assertEquals(OperationResult.Accepted, session.refreshRoomController())
        assertEquals(null, fake.controller)
        assertEquals(OperationResult.Rejected(RejectReason.NOT_AUTHORIZED),
            session.requestStartMatch(PlayerId("first"), fake.generation))
        assertEquals(0, fake.startCalls)
    }

    @Test
    fun `specified uid mode remains explicitly unsupported`() {
        assertThrows(IllegalArgumentException::class.java) { RoomHostPolicyMode.SPECIFIED_UID.createPolicy() }
    }

    @Test
    fun `first mode ignores stale generation and disconnected players`() {
        val fake = FakeGame().apply {
            phase = EnginePhase.LOBBY
            players = listOf(player("stale", 0).copy(generation = MatchGeneration(0)),
                player("offline", 1, connected = false), player("current", 2))
        }
        GameSession(fake.ports(), hostPolicy = RoomHostPolicyMode.FIRST_PLAYER.createPolicy()).refreshRoomController()
        assertEquals(PlayerId("current"), fake.controller)
    }

    @Test
    fun `session loop grants control then consumes requests exactly once`() {
        val fake = FakeGame().apply {
            phase = EnginePhase.LOBBY
            players = listOf(player("first", 1), player("second", 2))
            pendingStartRequests += ControllerStartRequest(PlayerId("second"), generation)
            pendingStartRequests += ControllerStartRequest(PlayerId("first"), generation)
        }
        val session = GameSession(fake.ports())
        val results = session.processPendingRoomRequests()
        assertEquals(listOf(OperationResult.Rejected(RejectReason.NOT_AUTHORIZED), OperationResult.Accepted), results.startRequests.map { it.result })
        assertEquals(EnginePhase.IN_MATCH, session.phase())
        session.processPendingRoomRequests()
        assertEquals(1, fake.startCalls)
    }

    @Test
    fun `joining order decides control independently of slots and roster order`() {
        val fake = FakeGame().apply {
            phase = EnginePhase.LOBBY
            players = listOf(player("second", 2, slot = 0), player("first", 1, slot = 8), player("internal", 0, human = false))
        }
        val session = GameSession(fake.ports())
        assertEquals(OperationResult.Accepted, session.refreshRoomController())
        assertEquals(PlayerId("first"), fake.controller)
        fake.players = fake.players.map { if (it.id == PlayerId("first")) it.copy(connected = false) else it }
        session.refreshRoomController()
        assertEquals(PlayerId("second"), fake.controller)
        fake.players = emptyList()
        session.refreshRoomController()
        assertEquals(null, fake.controller)
    }

    @Test
    fun `rejected authority grant does not permit client start`() {
        val fake = FakeGame().apply {
            phase = EnginePhase.LOBBY
            players = listOf(player("first", 1))
            rejectController = true
        }
        val session = GameSession(fake.ports())
        assertEquals(OperationResult.Rejected(RejectReason.UNSUPPORTED), session.refreshRoomController())
        assertEquals(OperationResult.Rejected(RejectReason.NOT_AUTHORIZED), session.requestStartMatch(PlayerId("first"), fake.generation))
        assertEquals(0, fake.startCalls)
    }

    @Test
    fun `manual transfer keeps its target while online and falls back after leaving`() {
        val fake = FakeGame().apply {
            phase = EnginePhase.LOBBY
            players = listOf(player("first", 1), player("second", 2))
        }
        val session = GameSession(fake.ports())
        session.refreshRoomController()
        assertEquals(PlayerId("first"), fake.controller)

        assertEquals(OperationResult.Accepted, session.transferControllerTo(PlayerId("second")))
        assertEquals(PlayerId("second"), fake.controller)
        // 自动选主每轮都会运行；手动房主不能被刷回最早进房的玩家。
        repeat(3) { assertEquals(OperationResult.Accepted, session.refreshRoomController()) }
        assertEquals(PlayerId("second"), fake.controller)

        fake.players = fake.players.filter { it.id != PlayerId("second") }
        session.refreshRoomController()
        assertEquals(PlayerId("first"), fake.controller)
    }

    @Test
    fun `transfer requires lobby and an online human`() {
        val fake = FakeGame().apply {
            phase = EnginePhase.LOBBY
            players = listOf(player("first", 1), player("offline", 2, connected = false), player("ai", 3, human = false))
        }
        val session = GameSession(fake.ports())
        session.refreshRoomController()
        assertEquals(OperationResult.Rejected(RejectReason.NOT_AUTHORIZED),
            session.transferControllerTo(PlayerId("missing")))
        assertEquals(OperationResult.Rejected(RejectReason.NOT_AUTHORIZED),
            session.transferControllerTo(PlayerId("offline")))
        assertEquals(OperationResult.Rejected(RejectReason.NOT_AUTHORIZED),
            session.transferControllerTo(PlayerId("ai")))
        fake.phase = EnginePhase.IN_MATCH
        assertEquals(OperationResult.Rejected(RejectReason.INVALID_STATE),
            session.transferControllerTo(PlayerId("first")))
    }
}
