package tserver.launcher.bootstrap

import tserver.api.MessageScope
import tserver.api.RoomPhase
import tserver.game.EnginePhase
import tserver.runtime.GameSession
import tserver.runtime.application.WorkerReplacementRequest
import tserver.runtime.application.WorkerReplacementSubmission
import tserver.runtime.application.WorkerReplacementSubmission.*
import tserver.runtime.io.PluginNativeServices
import tserver.runtime.room.LedgerRegistrationAdmission

/** Owner-thread handoff to the parent. Once published, this JVM leaves the serving loop. */
internal class WorkerRetirement(
    private val submit: (String) -> WorkerReplacementSubmission,
    private val work: PluginNativeServices,
    private val stopping: () -> Boolean,
) {
    private var publication: WorkerReplacementSubmission? = null
    val committed: Boolean get() = publication == ACCEPTED || publication == UNKNOWN
    val uncertain: Boolean get() = publication == UNKNOWN
    fun afterMatch(session: GameSession, admission: LedgerRegistrationAdmission): WorkerReplacementRequest =
        WorkerReplacementRequest { scope, id ->
            when {
                committed || stopping() -> BUSY
                !admission.pauseForReplacement() -> BUSY
                else -> try {
                    submitDrained(id) { session.matches(scope) }
                } finally {
                    if (!committed) admission.resumeAdmission()
                }
            }
        }

    /** Idle recovery already owns a reviewed admission pause. */
    fun afterIdleReview(id: String): WorkerReplacementSubmission = submitDrained(id)

    /** Administrative restart runs the normal shutdown path, including cancellation and drain. */
    fun manually(id: String): WorkerReplacementSubmission = publish(id)

    private fun submitDrained(id: String, current: () -> Boolean = { true }): WorkerReplacementSubmission {
        if (committed || stopping() || !work.pauseSubmissionsIfDrained()) return BUSY
        return try {
            if (current()) publish(id) else BUSY
        } finally {
            if (!committed) work.resumeSubmissions()
        }
    }

    private fun publish(id: String): WorkerReplacementSubmission {
        if (committed || stopping()) return BUSY
        return submit(id).also { publication = it }
    }

    private fun GameSession.matches(scope: MessageScope): Boolean = try {
        val report = report()
        val view = messageSnapshot()
        scope.phase == RoomPhase.IN_MATCH && report.phase == EnginePhase.IN_MATCH &&
            view != null && view.instanceId == scope.instanceId && view.sessionId == report.sessionId &&
            view.phase == report.phase && view.generation == report.generation &&
            report.sessionId.value == scope.sessionId && report.generation.value == scope.generation
    } catch (_: Exception) {
        false
    }
}
