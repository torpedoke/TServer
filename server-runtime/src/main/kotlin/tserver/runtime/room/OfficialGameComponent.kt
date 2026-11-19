package tserver.runtime.room

import tserver.api.RoomStartResult
import tserver.api.application.RoomContext
import tserver.api.application.RoomState
import tserver.api.room.*
import tserver.game.OperationResult
import tserver.game.OperationFailureCode
import tserver.game.RejectReason
import tserver.room.*
import tserver.runtime.application.HostedGameRoom

enum class OfficialRoomMode { GAME, LOBBY }

fun interface OfficialRoomFactory {
    fun create(room: RoomRef, mode: OfficialRoomMode): HostedGameRoom
}

class OfficialGameComponent(private val mode: OfficialRoomMode, private val factory: OfficialRoomFactory) : RoomComponent {
    private val thread = RoomThread()
    var hosted: HostedGameRoom? = null
        private set
    private var pending = false

    override fun start(context: RoomComponentContext) {
        thread.check()
        val target = factory.create(context.room, mode)
        hosted = target
        target.managePluginsExternally()
        check(target.open() == OperationResult.Accepted) { "Official room could not be opened" }
        context.publish(StandardRoomCapabilityContracts.GAME_ENGINE, object : RoomGameEngineCapability {})
        context.publish(StandardRoomCapabilityContracts.BATTLEROOM, object : RoomBattleRoomCapability {})
        context.publish(StandardRoomCapabilityContracts.ROSTER, object : RoomRosterCapability {
            override fun players() = target.roomSnapshot()?.takeIf { it.sampleQuality == RoomSampleQuality.FRESH }?.players
        })
        if (mode == OfficialRoomMode.GAME) {
            context.publish(StandardRoomCapabilityContracts.AUTHORITATIVE_GAME, object : RoomAuthoritativeGameCapability {
                override fun state(): RoomGameState {
                    val snapshot = target.roomSnapshot() ?: return RoomGameState(null, RoomGamePhase.LOADING, 0, RoomSampleQuality.NEVER_SAMPLED)
                    val phase = when (snapshot.state) {
                        RoomState.OPENING -> RoomGamePhase.LOADING
                        RoomState.LOBBY -> RoomGamePhase.LOBBY
                        RoomState.IN_MATCH -> RoomGamePhase.IN_MATCH
                        RoomState.CLOSING -> RoomGamePhase.ENDING
                        RoomState.CLEANUP_FAILED -> RoomGamePhase.ENDING
                    }
                    return RoomGameState(snapshot.context, phase, snapshot.players.count { !it.spectator }, snapshot.sampleQuality)
                }
            })
            context.publish(StandardRoomCapabilityContracts.START_GAME, object : RoomStartGameCapability {
                override fun requestStart(expected: RoomContext): RoomStartResult {
                    val snapshot = target.roomSnapshot() ?: return RoomStartResult.UNAVAILABLE
                    val report = target.session.report()
                    if (snapshot.context != expected || report.sessionId.value != expected.sessionId || report.generation.value != expected.generation) return RoomStartResult.STALE
                    if (snapshot.state != RoomState.LOBBY) return RoomStartResult.WRONG_PHASE
                    return when (val result = target.session.startMatch()) {
                        OperationResult.Accepted -> RoomStartResult.ACCEPTED
                        is OperationResult.Rejected -> when {
                            result.reason == RejectReason.STALE_GENERATION || result.reason == RejectReason.DESTROYED ||
                                result.detail?.code == OperationFailureCode.STALE_FACTS -> RoomStartResult.STALE
                            result.reason == RejectReason.INVALID_STATE -> RoomStartResult.WRONG_PHASE
                            result.reason == RejectReason.UNSUPPORTED -> RoomStartResult.UNAVAILABLE
                            else -> RoomStartResult.FAILED
                        }
                    }
                }
            })
        }
    }

    override fun step() {
        thread.check()
        try { requireNotNull(hosted).step() }
        catch (error: Exception) {
            java.util.logging.Logger.getLogger(javaClass.name).log(java.util.logging.Level.SEVERE, "Official room step failed", error)
            throw error
        }
    }

    override fun close(context: RoomCleanupContext) {
        thread.check()
        val target = hosted ?: return
        val result = if (pending) target.pollClose() else target.close()
        if (result == OperationResult.Accepted && target.isCloseConfirmed()) {
            hosted = null
            pending = false
        } else {
            pending = target.isClosePending()
            if (pending) throw RoomComponentClosePendingException()
            error("Official room cleanup is not confirmed")
        }
    }

    companion object {
        fun definition(mode: OfficialRoomMode) = RoomComponentDefinition(
            if (mode == OfficialRoomMode.GAME) StandardRoomComponents.OFFICIAL_GAME else StandardRoomComponents.OFFICIAL_LOBBY,
            buildSet {
                add(StandardRoomCapabilityContracts.GAME_ENGINE)
                add(StandardRoomCapabilityContracts.BATTLEROOM)
                add(StandardRoomCapabilityContracts.ROSTER)
                if (mode == OfficialRoomMode.GAME) {
                    add(StandardRoomCapabilityContracts.AUTHORITATIVE_GAME)
                    add(StandardRoomCapabilityContracts.START_GAME)
                }
            }, admissionCritical = true,
        )
    }
}
