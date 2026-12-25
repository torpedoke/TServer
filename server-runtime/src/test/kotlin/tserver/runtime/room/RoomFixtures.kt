package tserver.runtime.room

import tserver.room.*
import java.time.Duration

internal val testServer = ServerRef(ClusterId("cluster"), ServerId("server"))
internal val testCompatibility = CompatibilityKey("official115", "vanilla")
internal val testEndpoint = RedirectEndpoint("127.0.0.1", 5123)
internal val testBudget = RequestBudget(Duration.ofSeconds(10))
internal fun roomRef(id: String) = RoomRef(testServer, RoomInstanceId(id))
internal fun connection(room: String, id: String = "player") = ConnectionRef(roomRef(room), ConnectionId(id))
internal fun reservation(id: String, target: RoomRef = roomRef("target")) = ReservationRequest(
    TransferId(id), connection("entry", id), target, testCompatibility, testBudget,
)
internal fun descriptor(
    ref: RoomRef = roomRef("target"), specId: String = "game", occupied: Int = 0,
    pending: Int = 0, phase: GamePhase = GamePhase.LOBBY, capacity: Int = 4,
    compatibility: CompatibilityKey = testCompatibility,
) = RoomDescriptor(ref, GameRoomSpec(RoomSpecId(specId), compatibility), RoomLifecycle.READY, phase,
    AdmissionMode.HANDOFF_ONLY, RoomCapacity(capacity, occupied, pending), testEndpoint,
    setOf(RoomCapability.AUTHORITATIVE_GAME), setOf(PoolId("public")))

internal fun <T> RoomResult<T>.value(): T = (this as RoomResult.Value).value
internal fun <T> RoomCall<T>.result(): RoomResult<T> = requireNotNull(poll())

internal class TestTransport(var state: ConnectionState? = ConnectionState(connection("entry"), RoomRole.ENTRY, null)) : ConnectionTransport {
    override var capabilities = setOf(RoomCapability.REDIRECT, RoomCapability.BATTLEROOM, RoomCapability.DIRECT_MESSAGE)
    var redirectCount = 0
    var redirectResult: RedirectSubmission = RedirectSubmission.Submitted
    var redirectedEndpoint: RedirectEndpoint? = null
    var rosterAvailable = true
    override fun snapshot(): List<ConnectionState>? = if (rosterAvailable) listOfNotNull(state) else null
    override fun connection(ref: ConnectionRef): ConnectionState? = state?.takeIf { it.ref == ref }
    override fun redirect(ref: ConnectionRef, endpoint: RedirectEndpoint): RedirectSubmission {
        redirectCount++
        redirectedEndpoint = endpoint
        return redirectResult
    }
}
