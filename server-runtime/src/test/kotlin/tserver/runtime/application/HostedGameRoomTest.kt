package tserver.runtime.application

import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import tserver.game.OperationResult
import tserver.game.EnginePhase
import tserver.game.GameplayContext
import tserver.game.MatchGeneration
import tserver.game.SessionId
import tserver.game.UnitQueryResult
import tserver.game.UnitSnapshot
import tserver.game.UnitView
import tserver.api.application.RoomState
import tserver.runtime.FakeGame
import tserver.runtime.GameSession
import java.time.Duration

class HostedGameRoomTest {
    @Test
    fun `injected room orchestrates open publish and confirmed cleanup without official implementation`() {
        val game = FakeGame()
        var opened = 0
        val announcementChanges = mutableListOf<Boolean>()
        val room = HostedGameRoom(GameSession(game.ports()), null, null,
            onOpened = { opened++ }, setReturnAnnouncementsManaged = { announcementChanges += it })
        val host = RoomHost { room }
        assertEquals(OperationResult.Accepted, host.open())
        assertEquals(1, opened)
        assertEquals(RoomState.LOBBY, room.roomSnapshot()?.state)
        room.step()
        assertEquals(OperationResult.Accepted, host.close())
        assertTrue(room.isCloseConfirmed())
        assertNull(host.room)
        assertEquals(listOf(false), announcementChanges)
    }

    @Test
    fun `injected startup failure cleans the same room and does not publish open state`() {
        val game = FakeGame()
        val room = HostedGameRoom(GameSession(game.ports()), null, null, onOpened = { error("startup view failed") })
        val host = RoomHost { room }
        assertTrue(host.open() is OperationResult.Rejected)
        assertEquals(HostState.CLOSED, host.state)
        assertNull(host.room)
        assertTrue(room.isCloseConfirmed())
    }

    @Test
    fun `published room includes a rate limited unit snapshot from the room loop`() {
        val game = FakeGame()
        var now = 0L
        game.unitRead = {
            UnitQueryResult.Available(UnitSnapshot(
                context = GameplayContext(SessionId("fake"), MatchGeneration(1), game.epoch),
                tick = 4,
                units = listOf(UnitView(
                    ref = tserver.game.UnitRef(
                        GameplayContext(SessionId("fake"), MatchGeneration(1), game.epoch), 8),
                    typeKey = "builder",
                    ownerSlot = 0,
                    team = 1,
                    hp = 60.0,
                    maxHp = 60.0,
                    x = 2.0,
                    y = 3.0,
                    dead = false,
                    instanceTags = null,
                    declaredTags = null,
                    memory = null,
                    actionIds = null,
                )),
            ))
        }
        val room = HostedGameRoom(
            GameSession(game.ports()),
            null,
            null,
            unitSampleInterval = Duration.ofSeconds(5),
            unitSampleNanoTime = { now },
        )
        val host = RoomHost { room }
        assertEquals(OperationResult.Accepted, host.open())
        game.phase = EnginePhase.IN_MATCH

        room.step()
        val first = room.roomSnapshot()?.unitSnapshot
        assertEquals(4L, first?.tick)
        assertEquals(listOf(8L), first?.units?.map { it.unitId })
        assertEquals(1, game.unitQueries.size)

        now = Duration.ofSeconds(4).toNanos()
        room.step()
        assertEquals(1, game.unitQueries.size)

        now = Duration.ofSeconds(5).toNanos()
        room.step()
        assertEquals(2, game.unitQueries.size)
    }
}
