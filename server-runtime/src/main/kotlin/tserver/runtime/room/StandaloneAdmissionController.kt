package tserver.runtime.room

import tserver.game.EnginePhase
import tserver.game.OperationResult
import tserver.game.RejectReason
import tserver.runtime.GameSession
import tserver.room.RoomResult
import java.time.Duration

/**
 * Single official room: backend-confirmed limit capped by the configured standalone capacity,
 * plus the same atomic admission/start authority as Worker.
 */
class StandaloneAdmissionController(
    private val ledger: RoomAdmissionLedger,
    private val session: GameSession,
    private val capacity: () -> Int?,
    private val accepting: () -> Boolean,
    private val freshness: Duration = Duration.ofSeconds(5),
    private val nanoTime: () -> Long = System::nanoTime,
    private val resumeAuthority: SessionResumeAuthority? = null,
    private val configuredCapacity: Int? = null,
) : AutoCloseable {
    private val ownerThread = Thread.currentThread()
    private var closed = false
    private var wasMatch = false
    private fun owner() { check(Thread.currentThread() === ownerThread) { "Admission publication requires host thread" } }
    init {
        require(!freshness.isNegative && !freshness.isZero && freshness <= Duration.ofMinutes(5))
        require(resumeAuthority == null || resumeAuthority.belongsTo(ledger))
        require(configuredCapacity == null || configuredCapacity > 0) { "Configured capacity must be positive" }
    }
    private val startGuard = StartAdmissionGuard(ledger)
    fun guardStart(start: () -> OperationResult): OperationResult {
        owner()
        if (closed) return OperationResult.Rejected(RejectReason.DESTROYED)
        resumeAuthority?.invalidate()
        return startGuard.start(start)
    }
    var emptyLobbyGeneration: tserver.game.MatchGeneration? = null
        private set

    fun step() {
        emptyLobbyGeneration = null
        owner()
        if (closed) return
        val began = nanoTime()
        val occupancyRevision = ledger.existingOccupancyRevision()
        try {
            val report = session.report()
            val lobby = report.phase == EnginePhase.LOBBY
            val limit = requireNotNull(capacity()) { "Registration capacity unavailable" }
            require(limit >= 0) { "Registration capacity unavailable" }
            val effectiveLimit = configuredCapacity?.let { minOf(limit, it) } ?: limit
            val snapshot = session.snapshot()
            val after = session.report()
            require(snapshot.sessionId == report.sessionId && snapshot.generation == report.generation &&
                after.sessionId == report.sessionId && after.generation == report.generation && after.phase == report.phase) {
                "Stale admission snapshot"
            }
            val lifecycleAllows = accepting()
            val policyAllows = lifecycleAllows && session.admissionPolicyAllows()
            val allowed = lobby && policyAllows
            val current = session.report()
            require(current.sessionId == report.sessionId && current.generation == report.generation && current.phase == report.phase) {
                "Admission scope changed during policy evaluation"
            }
            val remaining = freshness.toNanos() - (nanoTime() - began)
            require(remaining > 0) { "Admission sampling deadline exceeded" }
            // Only AI/local occupancy enters this term; remote admitted humans belong to ledger alone.
            val ai = snapshot.players.count { it.ai == true }
            ledger.updateCapacity(effectiveLimit)
            if (wasMatch && lobby) { ledger.endStart(); wasMatch = false }
            if (report.phase == EnginePhase.IN_MATCH) wasMatch = true
            ledger.publish(allowed, ai, Duration.ofNanos(remaining), occupancyRevision)
            if (policyAllows && (!lobby || !ledger.startInProgress()))
                resumeAuthority?.publish(report, snapshot, freshness, began)
            else resumeAuthority?.invalidate()
            ledger.maintain()
            if (allowed && snapshot.lobbySettings != null && snapshot.tick == null && snapshot.controller == null &&
                snapshot.startAttempt == null && snapshot.players.all { it.ai == true && !it.remoteHuman }) {
                emptyLobbyGeneration = report.generation
            }
        } catch (error: Throwable) {
            ledger.invalidatePublication()
            resumeAuthority?.invalidate()
            if (error is VirtualMachineError || error is ThreadDeath) throw error
            // No stale cached gate survives sampling/identity/capacity failure.
        }
    }
    override fun close() { owner(); if (!closed) { closed = true; resumeAuthority?.close(); ledger.close() } }
}
