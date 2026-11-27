package tserver.runtime.application

import tserver.api.MessageScope

/** Launcher-owned admission barrier and process handoff for an already validated room decision. */
fun interface WorkerReplacementRequest {
    fun request(scope: MessageScope, operationId: String): WorkerReplacementSubmission
}

enum class WorkerReplacementSubmission {
    /** The request is published to the supervisor channel. New worker readiness is separate. */
    ACCEPTED,
    /** Nothing was submitted. The same plan can be revalidated after work drains. */
    BUSY,
    /** Nothing was submitted and the supervisor could not accept this request. */
    UNAVAILABLE,
    /** Publication could not be confirmed. The caller must not retry or reopen admission. */
    UNKNOWN,
}
