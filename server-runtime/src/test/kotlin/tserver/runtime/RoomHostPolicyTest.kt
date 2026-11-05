package tserver.runtime

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test
import tserver.game.EnginePhase
import tserver.game.MatchGeneration
import tserver.game.OperationResult
import tserver.game.PlayerId
import tserver.game.PlayerView
import tserver.game.RejectReason
import tserver.game.ControllerStartRequest
import tserver.room.ClusterId
import tserver.room.RoomInstanceId
import tserver.room.RoomRef
import tserver.room.ServerId
import tserver.room.ServerRef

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
    fun `selected controller policy keeps its target until the registration is released`() {
        val fake = FakeGame().apply {
            phase = EnginePhase.LOBBY
            players = listOf(player("first", 1), player("second", 2))
        }
        val runtime = policyRuntime()
        val session = GameSession(fake.ports(), policyRuntime = runtime)
        runtime.select(tserver.api.policy.PolicySelection(
            controller = tserver.api.policy.PolicyId("example", "afk"),
        ))
        var target: String? = "second"
        val registration = runtime.forOwner("example") { true }.registerController(
            "afk", tserver.api.policy.ControllerPolicy { facts ->
                target?.takeIf { candidate -> facts.connections.any { it.playerId == candidate } }
                    ?.let { tserver.api.policy.ControllerDecision.Assign(it) }
                    ?: tserver.api.policy.ControllerDecision.UseDefault
            },
        )
        assertEquals(OperationResult.Accepted, session.refreshRoomController())
        assertEquals(PlayerId("second"), fake.controller)
        // 每轮都会评估；策略持续 Assign 时不能被官方默认选主刷回最早进房的玩家。
        repeat(3) { assertEquals(OperationResult.Accepted, session.refreshRoomController()) }
        assertEquals(PlayerId("second"), fake.controller)

        // 释放注册恢复内置默认，不留宿主隐藏覆盖字段。
        registration.close()
        assertEquals(OperationResult.Accepted, session.refreshRoomController())
        assertEquals(PlayerId("first"), fake.controller)

        target = null
        runtime.forOwner("example") { true }.registerController(
            "afk", tserver.api.policy.ControllerPolicy { tserver.api.policy.ControllerDecision.NoController },
        )
        assertEquals(OperationResult.Accepted, session.refreshRoomController())
        assertEquals(null, fake.controller)
    }

    @Test
    fun `controller policy cannot grant control to an ineligible connection`() {
        val fake = FakeGame().apply {
            phase = EnginePhase.LOBBY
            players = listOf(player("first", 1), player("offline", 2, connected = false),
                player("ai", 3, human = false))
        }
        val runtime = policyRuntime()
        val session = GameSession(fake.ports(), policyRuntime = runtime)
        runtime.select(tserver.api.policy.PolicySelection(
            controller = tserver.api.policy.PolicyId("example", "afk"),
        ))
        assertEquals(OperationResult.Accepted, session.refreshRoomController())
        assertEquals(PlayerId("first"), fake.controller)
        for (candidate in listOf("missing", "offline", "ai")) {
            runtime.forOwner("example") { true }.registerController(
                "afk", tserver.api.policy.ControllerPolicy {
                    tserver.api.policy.ControllerDecision.Assign(candidate)
                },
            )
            assertEquals(OperationResult.Rejected(RejectReason.NOT_AUTHORIZED), session.refreshRoomController())
            assertEquals(PlayerId("first"), fake.controller)
            runtime.revokeOwner("example")
        }
    }

    @Test
    fun `controller policy is only evaluated in the lobby`() {
        val fake = FakeGame().apply {
            phase = EnginePhase.IN_MATCH
            players = listOf(player("first", 1), player("second", 2))
        }
        val runtime = policyRuntime()
        var evaluations = 0
        runtime.select(tserver.api.policy.PolicySelection(
            controller = tserver.api.policy.PolicyId("example", "afk"),
        ))
        runtime.forOwner("example") { true }.registerController(
            "afk", tserver.api.policy.ControllerPolicy { evaluations++; tserver.api.policy.ControllerDecision.Assign("second") },
        )
        val session = GameSession(fake.ports(), policyRuntime = runtime)
        assertEquals(OperationResult.Rejected(RejectReason.INVALID_STATE), session.refreshRoomController())
        assertEquals(0, evaluations)
        assertNull(fake.controller)
    }

    private fun policyRuntime() = tserver.runtime.policy.RoomPolicyRuntime(
        RoomRef(ServerRef(ClusterId("cluster"), ServerId("server")), RoomInstanceId("room")),
    )
}
