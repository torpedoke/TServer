package tserver.launcher

import java.time.Duration
import tserver.game.EnginePhase
import tserver.runtime.room.RoomAdmissionLedger

/** Single-server counterpart of the worker's phase publication and idempotency maintenance. */
internal class LocalAdmissionPublication {
    private val matchReturn = AdmissionMatchReturn()

    fun publish(ledger: RoomAdmissionLedger, phase: EnginePhase?, accepting: Boolean, ai: Int, revision: Long) {
        matchReturn.observe(ledger, phase)
        ledger.maintain()
        ledger.publish(accepting, ai, Duration.ofSeconds(5), revision)
    }
}

/** Shared by single-server and worker publication; transitional phases must retain the match fact. */
internal class AdmissionMatchReturn {
    private var previous: RoomAdmissionLedger? = null
    private var sawMatch = false

    fun observe(ledger: RoomAdmissionLedger, phase: EnginePhase?) {
        if (previous !== ledger) {
            previous = ledger
            sawMatch = false
        }
        if (phase == EnginePhase.IN_MATCH) sawMatch = true
        else if (phase == EnginePhase.LOBBY && sawMatch) {
            // A lobby sample while a start is still pending must not reopen the gate.
            ledger.endStart()
            sawMatch = false
        }
    }
}
