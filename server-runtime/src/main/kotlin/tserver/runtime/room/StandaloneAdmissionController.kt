package tserver.runtime.room

import tserver.game.EnginePhase
import tserver.game.OperationResult
import tserver.game.RejectReason
import tserver.runtime.GameSession
import tserver.room.RoomResult
import java.time.Duration

/** Single official room: backend-confirmed limit + the same atomic admission/start authority as Worker. */
class StandaloneAdmissionController(
    private val ledger: RoomAdmissionLedger,
    private val session: GameSession,
    private val capacity: () -> Int?,
    private val accepting: () -> Boolean,
    private val freshness: Duration = Duration.ofSeconds(5),
    private val nanoTime: () -> Long = System::nanoTime,
) : AutoCloseable {
    private val ownerThread = Thread.currentThread()
    private var closed = false
    private var wasMatch = false
    private fun owner() { check(Thread.currentThread() === ownerThread) { "Admission publication requires host thread" } }
    init { require(!freshness.isNegative && !freshness.isZero && freshness <= Duration.ofMinutes(5)) }
    fun guardStart(start: () -> OperationResult): OperationResult {
        owner()
        if (closed || ledger.beginStart() !is RoomResult.Value) return OperationResult.Rejected(RejectReason.INVALID_STATE)
        return try {
            start().also { if (it is OperationResult.Rejected) ledger.endStart() }
        } catch (error: Throwable) {
            ledger.invalidatePublication()
            if (error is VirtualMachineError || error is ThreadDeath) throw error
            // An exception may follow submission. Keep the start barrier until authoritative phase evidence.
            throw error
        }
    }
    fun step() {
        owner()
        if (closed) return
        val began = nanoTime()
        try {
            val report = session.report()
            val lobby = report.phase == EnginePhase.LOBBY
            val limit = requireNotNull(capacity()) { "Registration capacity unavailable" }
            require(limit >= 0) { "Registration capacity unavailable" }
            val snapshot = session.snapshot()
            val after = session.report()
            require(snapshot.sessionId == report.sessionId && snapshot.generation == report.generation &&
                after.sessionId == report.sessionId && after.generation == report.generation && after.phase == report.phase) {
                "Stale admission snapshot"
            }
            val allowed = lobby && accepting() && session.admissionPolicyAllows()
            val current = session.report()
            require(current.sessionId == report.sessionId && current.generation == report.generation && current.phase == report.phase) {
                "Admission scope changed during policy evaluation"
            }
            val remaining = freshness.toNanos() - (nanoTime() - began)
            require(remaining > 0) { "Admission sampling deadline exceeded" }
            // Only AI/local occupancy enters this term; remote admitted humans belong to ledger alone.
            val ai = snapshot.players.count { it.ai == true }
            ledger.updateCapacity(limit)
            if (wasMatch && lobby) ledger.endStart()
            wasMatch = report.phase == EnginePhase.IN_MATCH
            ledger.publish(allowed, ai, Duration.ofNanos(remaining))
            ledger.maintain()
        } catch (error: Throwable) {
            ledger.invalidatePublication()
            if (error is VirtualMachineError || error is ThreadDeath) throw error
            // No stale cached gate survives sampling/identity/capacity failure.
        }
    }
    override fun close() { owner(); if (!closed) { closed = true; ledger.close() } }
}
