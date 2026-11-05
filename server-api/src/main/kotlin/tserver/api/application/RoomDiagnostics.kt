package tserver.api.application

import tserver.room.RoomRef
import java.time.Instant
import java.util.Collections

/** Owner-thread publications only. Reading never executes a plugin or samples an engine. */
enum class DiagnosticsAvailability { AVAILABLE, UNSUPPORTED }

class RoomDiagnosticsReport(
    val availability: DiagnosticsAvailability,
    rooms: List<RoomDiagnosticsSnapshot> = emptyList(),
) {
    val rooms: List<RoomDiagnosticsSnapshot> = frozen(rooms)
    companion object {
        val Unsupported: RoomDiagnosticsReport = RoomDiagnosticsReport(DiagnosticsAvailability.UNSUPPORTED)
    }
}

/** Bounded, redacted metadata. No chat, credentials, answers, player IDs or plugin payloads. */
class RoomDiagnosticsSnapshot(
    val room: RoomRef,
    val state: String,
    val sampledAt: Instant,
    val sequence: Long,
    val configuration: RoomConfigurationDiagnostic?,
    plugins: List<PluginRuntimeDiagnostic>,
    providers: List<PolicyProviderDiagnostic>,
    decisions: List<PolicyDecisionDiagnostic>,
    protections: List<ProtectionDiagnostic>,
    operations: List<IntentDiagnostic>,
    admission: List<AdmissionDiagnostic>,
    presentations: List<PresentationDiagnostic> = emptyList(),
) {
    val plugins: List<PluginRuntimeDiagnostic> = frozen(plugins)
    val providers: List<PolicyProviderDiagnostic> = frozen(providers)
    val decisions: List<PolicyDecisionDiagnostic> = frozen(decisions)
    val protections: List<ProtectionDiagnostic> = frozen(protections)
    val operations: List<IntentDiagnostic> = frozen(operations)
    val admission: List<AdmissionDiagnostic> = frozen(admission)
    val presentations: List<PresentationDiagnostic> = frozen(presentations)
}

data class RoomConfigurationDiagnostic(
    val specId: String, val desiredRevision: Long, val appliedRevision: Long?,
    val digest: String, val state: String,
)

class PluginRuntimeDiagnostic(
    val id: String, val enabled: Boolean, val active: Boolean, val required: Boolean, val state: String,
    consume: List<String>, provide: List<String>, policyDomains: List<String>,
) {
    val consume: List<String> = frozen(consume)
    val provide: List<String> = frozen(provide)
    val policyDomains: List<String> = frozen(policyDomains)
}

data class PolicyProviderDiagnostic(
    val domain: String, val id: String, val registered: Boolean, val selected: Boolean,
    val authorized: Boolean, val active: Boolean,
)

/** Codes are host-owned names; no Throwable.message or arbitrary provider text. */
data class PolicyDecisionDiagnostic(
    val domain: String, val provider: String?, val decision: String, val reason: String?,
    val configurationRevision: Long, val observedAt: Instant,
)

data class ProtectionDiagnostic(
    val provider: String, val kind: String, val scope: String, val deadline: Instant,
    val remainingMillis: Long,
)

data class IntentDiagnostic(
    val id: String, val owner: String, val state: String, val failure: String?, val blocker: String,
    val action: String, val acceptedAt: Instant?, val remainingMillis: Long, val revision: Long,
)

/** Request contents and identifiers are deliberately excluded. */
data class AdmissionDiagnostic(val state: String, val count: Int)

data class PresentationDiagnostic(
    val slot: String, val provider: String?, val registered: Boolean, val selected: Boolean,
    val authorized: Boolean, val active: Boolean, val lastOutcome: String?,
)

private fun <T> frozen(values: List<T>): List<T> = Collections.unmodifiableList(ArrayList(values))
