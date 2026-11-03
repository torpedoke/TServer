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

    // Keep the original constructor, including its Kotlin default-argument ABI, unchanged.
    // These references are assigned only by the additive constructor before publication.
    private var writerSnapshot: RoomWriterDiagnostic? = null
    private var automationSnapshot: RoomAutomationDiagnostic? = null
    val writers: RoomWriterDiagnostic? get() = writerSnapshot
    val automation: RoomAutomationDiagnostic? get() = automationSnapshot

    constructor(
        room: RoomRef,
        state: String,
        sampledAt: Instant,
        sequence: Long,
        configuration: RoomConfigurationDiagnostic?,
        plugins: List<PluginRuntimeDiagnostic>,
        providers: List<PolicyProviderDiagnostic>,
        decisions: List<PolicyDecisionDiagnostic>,
        protections: List<ProtectionDiagnostic>,
        operations: List<IntentDiagnostic>,
        admission: List<AdmissionDiagnostic>,
        presentations: List<PresentationDiagnostic>,
        writers: RoomWriterDiagnostic?,
        automation: RoomAutomationDiagnostic?,
    ) : this(room, state, sampledAt, sequence, configuration, plugins, providers, decisions,
        protections, operations, admission, presentations) {
        writerSnapshot = writers
        automationSnapshot = automation
    }
}

/** Explicit single owners. Null in a domain means none; a null snapshot means not published. */
data class RoomWriterDiagnostic(
    val teams: String?, val settings: String?, val members: String?, val moderation: String?,
) {
    init {
        require(listOfNotNull(teams, settings, members, moderation).all {
            it.matches(Regex("[a-z][a-z0-9_-]{0,63}"))
        }) { "Invalid diagnostic writer ID" }
    }
}

/** Constant-size owner-thread projection. No scope identities, player IDs, payloads or exceptions. */
data class RoomAutomationDiagnostic(
    val boundary: Long,
    val pending: Int,
    val unknownScope: Boolean,
    val rejectedAdmissions: Long,
    val rejectedExecutions: Long,
    val droppedReceipts: Long,
    val lastCode: String?,
) {
    init {
        require(boundary >= 0 && pending >= 0 && rejectedAdmissions >= 0 && rejectedExecutions >= 0 && droppedReceipts >= 0) {
            "Diagnostic counters must be nonnegative"
        }
        require(lastCode == null || lastCode.matches(Regex("[A-Z][A-Z0-9_]{0,63}"))) {
            "Diagnostic code must be a bounded host code"
        }
    }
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
