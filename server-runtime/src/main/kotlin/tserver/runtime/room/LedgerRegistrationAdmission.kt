package tserver.runtime.room

import tserver.api.policy.*
import tserver.game.*
import tserver.room.*
import java.time.Duration
import java.util.UUID

/** The same atomic token/capacity authority is retained; the optional policy runtime never owns seats. */
class LedgerRegistrationAdmission(
    private val ledger: RoomAdmissionLedger,
    private val runtime: ConnectionAdmissionRuntime? = null,
    private val nanoTime: () -> Long = System::nanoTime,
    private val timeout: Duration = Duration.ofSeconds(5),
    private val maxTickets: Int = 128,
    private val authentication: tserver.runtime.auth.RegistrationAuthentication? = null,
    private val resumeAuthority: SessionResumeAuthority? = null,
) : DeferredRegistrationAdmission {
    private val lock = Any()
    private val tickets = mutableMapOf<ConnectionId, Ticket>()
    private val admittedConnections = mutableSetOf<ConnectionId>()
    private val validatedResumeSlots = mutableMapOf<ConnectionId, Int>()
    // Preserve the path even if a publication revokes the authority's pending record.
    private val resumeConnections = mutableSetOf<ConnectionId>()
    init {
        require(runtime == null || runtime.room == ledger.room)
        require(resumeAuthority == null || resumeAuthority.belongsTo(ledger))
        require(maxTickets > 0 && !timeout.isNegative && !timeout.isZero && timeout <= Duration.ofMinutes(5))
    }
    private inner class Ticket(val attempt: RegistrationAttempt) : DeferredRegistrationTicket {
        val accepted = nanoTime()
        val id = UUID.randomUUID().toString()
        val attemptId = ConnectionAdmissionAttemptId("admission:$id")
        val connection = ConnectionRef(ledger.room, attempt.connection)
        var cancelled = false
        var registered = false
        var entered = false
        var slotValidated = false
        var finalRequest: ConnectionAdmissionRequest? = null
        val principal = authentication?.account(attempt.connection)
        val identity = AdmissionIdentity(attempt.claimedName, attempt.clientFingerprint, attempt.observedRemoteAddress,
            verifiedSubject = principal?.accountId,
            trust = if (principal != null) AdmissionIdentityTrust.AUTHENTICATED else if (attempt.claimedName != null || attempt.clientFingerprint != null) AdmissionIdentityTrust.CLIENT_DECLARED
                else if (attempt.observedRemoteAddress != null) AdmissionIdentityTrust.HOST_OBSERVED else AdmissionIdentityTrust.UNKNOWN)
        val first = ConnectionAdmissionRequest("registration:$id", ledger.room, connection = connection,
            stage = if (attempt.query == null) ConnectionAdmissionStage.DIRECT else ConnectionAdmissionStage.CLAIM,
            identity = identity, timeout = timeout, binding = if (SessionResumeAuthority.isResumeQuery(attempt.query))
                "direct-resume" else if (attempt.query?.startsWith(RoomAdmissionLedger.CONTENT_QUERY_PREFIX) == true) "direct-content" else attempt.query.orEmpty(),
            attemptId = attemptId)
        init { runtime?.submit(first) }
        private fun remaining() = Duration.ofNanos((timeout.toNanos() - (nanoTime() - accepted)).coerceAtLeast(0))
        override fun poll(): DeferredRegistrationDecision = synchronized(lock) {
            if (cancelled || remaining().isZero || authentication?.valid(attempt.connection) == false) return@synchronized DeferredRegistrationDecision.Deny("Admission expired or cancelled")
            if (runtime == null) return@synchronized DeferredRegistrationDecision.Allow
            if (finalRequest == null) {
                when (val status = runtime.status(first.requestId)) {
                    null -> return@synchronized DeferredRegistrationDecision.Deny("Admission unavailable")
                    else -> when (status.state) {
                        ConnectionAdmissionState.QUEUED, ConnectionAdmissionState.WAITING -> return@synchronized DeferredRegistrationDecision.Pending
                        ConnectionAdmissionState.ALLOWED -> {
                            if (!runtime.consume(first)) return@synchronized DeferredRegistrationDecision.Deny("Admission stale")
                            val final = first.copy(requestId = "final:$id", stage = ConnectionAdmissionStage.FINAL_REGISTER, timeout = remaining())
                            finalRequest = final
                            val receipt = runtime.submit(final)
                            if (receipt.state !in setOf(ConnectionAdmissionState.QUEUED, ConnectionAdmissionState.WAITING,
                                    ConnectionAdmissionState.ALLOWED, ConnectionAdmissionState.CONSUMED, ConnectionAdmissionState.COMMITTING)) {
                                runtime.settle(first, ConnectionAdmissionOutcomeState.DENIED,
                                    receipt.reason ?: ConnectionAdmissionReason.NOT_READY,
                                    outcomeStage = ConnectionAdmissionStage.FINAL_REGISTER)
                                return@synchronized DeferredRegistrationDecision.Deny("Final admission unavailable: ${receipt.reason}")
                            }
                        }
                        else -> return@synchronized DeferredRegistrationDecision.Deny("Admission denied: ${status.reason}")
                    }
                }
            }
            when (val status = runtime.status(finalRequest!!.requestId)) {
                null -> DeferredRegistrationDecision.Deny("Final admission unavailable")
                else -> when (status.state) {
                    ConnectionAdmissionState.QUEUED, ConnectionAdmissionState.WAITING, ConnectionAdmissionState.COMMITTING ->
                        DeferredRegistrationDecision.Pending
                    ConnectionAdmissionState.ALLOWED, ConnectionAdmissionState.CONSUMED ->
                        if (runtime.validate(first) && runtime.validate(finalRequest!!)) DeferredRegistrationDecision.Allow
                        else DeferredRegistrationDecision.Deny("Final admission stale")
                    else -> DeferredRegistrationDecision.Deny("Final admission denied: ${status.reason}")
                }
            }
        }
        override fun validateAllow(): Boolean = synchronized(lock) {
            !maintenance && !cancelled && !remaining().isZero && authentication?.valid(attempt.connection) != false && (runtime == null ||
                (finalRequest != null && runtime.validate(first) && runtime.validate(finalRequest!!)))
        }
        override fun cancel() = synchronized(lock) {
            if (!registered) {
                cancelled = true; runtime?.cancel(first.requestId); finalRequest?.let { runtime?.cancel(it.requestId) }
                if (entered) ledger.revokeRegistration(connection)
                authentication?.closed(attempt.connection)
            }
        }
    }
    private fun denied(reason: String) = object : DeferredRegistrationTicket {
        override fun poll() = DeferredRegistrationDecision.Deny(reason)
        override fun validateAllow() = false
        override fun cancel() = Unit
    }
    private var maintenance = false
    private var admissionEpoch = 0L

    /** Observe and freeze under the same locks as registration and seat allocation. */
    fun quietEpoch(): Long? = synchronized(lock) {
        if (tickets.values.any { !it.cancelled } || admittedConnections.isNotEmpty() || !ledger.quietForMaintenance()) null
        else admissionEpoch
    }

    fun pauseIfQuiet(epoch: Long): Boolean = synchronized(lock) {
        (quietEpoch() == epoch && ledger.pauseForMaintenance()).also { if (it) maintenance = true }
    }

    /** Atomically closes registration while preserving current players for the bounded shutdown handoff. */
    fun pauseForReplacement(): Boolean = synchronized(lock) {
        (!maintenance && tickets.values.none { !it.cancelled } && ledger.pauseForReplacement())
            .also { if (it) maintenance = true }
    }

    fun resumeAdmission() = synchronized(lock) { ledger.endMaintenance(); maintenance = false }

    override fun enqueue(attempt: RegistrationAttempt): DeferredRegistrationTicket = synchronized(lock) {
        admissionEpoch++
        if (maintenance) return@synchronized denied("Room maintenance")
        if (ledger.requiredContentRevision != null && attempt.query?.let {
                it.startsWith(RoomAdmissionLedger.CONTENT_QUERY_PREFIX) || it.startsWith(SessionResumeAuthority.CONTENT_QUERY_PREFIX)
            } != true) return@synchronized denied("This server requires a current client and its complete content package; please upgrade")
        tickets[attempt.connection]?.let {
            if (it.attempt == attempt && !it.cancelled) return@synchronized it
            it.cancel(); return@synchronized denied("Conflicting registration request")
        }
        // Retire expired/disconnected tickets only; live requests are never forgotten.
        tickets.entries.removeIf {
            val expired = it.value.cancelled || nanoTime() - it.value.accepted >= timeout.toNanos()
            if (expired) it.value.cancel()
            expired
        }
        if (tickets.size >= maxTickets) return@synchronized denied("Admission queue full")
        authentication?.claim(attempt)?.let { return@synchronized denied(it) }
        try { Ticket(attempt).also { tickets[attempt.connection] = it } }
        catch (_: IllegalArgumentException) { authentication?.closed(attempt.connection); denied("Invalid registration identity") }
    }
    override fun beforeRegister(connection: ConnectionId, query: String?): String? = beforeRegisterExisting(connection, query, null)
    override fun beforeRegisterExisting(connection: ConnectionId, query: String?, existingSlot: Int?): String? = synchronized(lock) {
        if (maintenance) return@synchronized "Room maintenance"
        val ticket = tickets[connection]
        if ((runtime != null || authentication != null) && ticket == null) return@synchronized "Request admission not authorized"
        if (ticket != null && (ticket.attempt.query != query || !ticket.validateAllow()))
            return@synchronized "Request admission expired or changed"
        if (runtime != null && ticket != null && !ticket.entered && !runtime.consume(ticket.finalRequest!!))
            return@synchronized "Request admission stale"
        val ref = ConnectionRef(ledger.room, connection)
        if (ledger.requiredContentRevision != null && query?.let {
                it.startsWith(RoomAdmissionLedger.CONTENT_QUERY_PREFIX) || it.startsWith(SessionResumeAuthority.CONTENT_QUERY_PREFIX)
            } != true) return@synchronized "This server requires the complete content package; please upgrade"
        val result = if (SessionResumeAuthority.isResumeQuery(query)) {
            if (authentication != null) return@synchronized "Resume unavailable"
            val content = query!!.startsWith(SessionResumeAuthority.CONTENT_QUERY_PREFIX)
            val proof = query.removePrefix(if (content) SessionResumeAuthority.CONTENT_QUERY_PREFIX else SessionResumeAuthority.QUERY_PREFIX)
            val parts = proof.split('_')
            val secret = if (content) parts.first() else proof
            val nonce = if (content && parts.size == 2) parts[1] else null
            if (!secret.matches(Regex("[0-9a-f]{64}"))) return@synchronized "Invalid resume credential"
            if (content && nonce?.matches(Regex("[0-9a-f]{32}")) != true) return@synchronized "Invalid resume attempt"
            resumeAuthority?.claim(secret, connection, existingSlot, if (content) 4 else 3, nonce) ?: return@synchronized "Resume unavailable"
        } else if (query?.startsWith(RoomAdmissionLedger.CONTENT_QUERY_PREFIX) == true) {
            val token = query.removePrefix(RoomAdmissionLedger.CONTENT_QUERY_PREFIX)
            if (!token.matches(Regex("[0-9a-f]{64}"))) return@synchronized "Invalid content lease"
            ledger.claimSync(token, ref, 4)
        } else if (authentication?.reconnect(connection) == true) ledger.claimAuthenticatedReconnect(ref) else if (authentication != null) ledger.claimDirect(ref) else if (query == null) ledger.claimDirect(ref) else if (query.startsWith(RoomAdmissionLedger.SYNC_QUERY_PREFIX)) {
            val token = query.removePrefix(RoomAdmissionLedger.SYNC_QUERY_PREFIX)
            if (!token.matches(Regex("[0-9a-f]{64}"))) return@synchronized "Invalid sync lease"
            ledger.claimSync(token, ref)
        } else {
            val token = try { HandoffToken(query) } catch (_: IllegalArgumentException) { return@synchronized "Invalid handoff token" }
            ledger.claim(token, ref)
        }
        when (result) {
            is RoomResult.Value -> {
                if (SessionResumeAuthority.isResumeQuery(query)) resumeConnections += connection
                ticket?.entered = true; null
            }
            is RoomResult.Rejected -> {
                ticket?.finalRequest?.let { request ->
                    val state = if (result.reason == RoomFailure.OUTCOME_UNKNOWN) ConnectionAdmissionOutcomeState.UNKNOWN
                        else ConnectionAdmissionOutcomeState.DENIED
                    runtime?.settle(request, state, result.reason.toAdmissionReason())
                }
                "Admission denied: ${result.reason}"
            }
            RoomResult.Unknown -> {
                ticket?.finalRequest?.let { runtime?.settle(it, ConnectionAdmissionOutcomeState.UNKNOWN) }
                "Admission unavailable"
            }
        }
    }
    override fun registeredSlot(connection: ConnectionId, slot: Int?): Boolean = synchronized(lock) {
        if (maintenance) return@synchronized false
        if (connection in resumeConnections && resumeAuthority?.validateSlot(connection, slot) != true) {
            tickets[connection]?.cancel()
            ledger.revokeRegistration(ConnectionRef(ledger.room, connection))
            return@synchronized false
        }
        if (connection in resumeConnections && slot != null) validatedResumeSlots[connection] = slot
        if (authentication?.validateSlot(connection, slot) == false) {
            tickets[connection]?.cancel()
            ledger.revokeRegistration(ConnectionRef(ledger.room, connection))
            return@synchronized false
        }
        tickets[connection]?.slotValidated = true
        registered(connection)
    }
    override fun registered(connection: ConnectionId): Boolean = synchronized(lock) {
        if (connection in admittedConnections) return@synchronized true
        if (maintenance) return@synchronized false
        val ticket = tickets[connection]
        if (connection in resumeConnections && connection !in validatedResumeSlots) return@synchronized false
        if (((runtime != null || authentication != null) && ticket == null) || (ticket != null && (!ticket.entered || !ticket.validateAllow()))) {
            ticket?.cancel()
            ledger.revokeRegistration(ConnectionRef(ledger.room, connection))
            return@synchronized false
        }
        if (authentication != null && ticket?.slotValidated != true) return@synchronized false
        val finalRequest = ticket?.finalRequest
        if (finalRequest != null && runtime != null && !runtime.beginCommit(finalRequest)) {
            ticket?.cancel()
            ledger.revokeRegistration(ConnectionRef(ledger.room, connection))
            return@synchronized false
        }
        val admissionResult = try {
            if (authentication?.registered(connection) == false) null
            else if (connection in resumeConnections) {
                if (resumeAuthority?.complete(connection, validatedResumeSlots[connection]) == true)
                    RoomResult.Value(Unit)
                else RoomResult.Rejected(RoomFailure.NOT_READY)
            } else ledger.admit(ConnectionRef(ledger.room, connection))
        } catch (failure: Throwable) {
            if (failure is VirtualMachineError || failure is ThreadDeath) throw failure
            if (failure is InterruptedException) Thread.currentThread().interrupt()
            finalRequest?.let { runtime?.settle(it, ConnectionAdmissionOutcomeState.UNKNOWN,
                ConnectionAdmissionReason.HANDLER_FAILED) }
            ticket?.cancel()
            ledger.revokeRegistration(ConnectionRef(ledger.room, connection))
            return@synchronized false
        }
        when (admissionResult) {
            is RoomResult.Value -> finalRequest?.let {
                runtime?.settle(it, ConnectionAdmissionOutcomeState.ADMITTED, admitted = ConnectionRef(ledger.room, connection))
            }
            is RoomResult.Rejected -> finalRequest?.let {
                val state = if (admissionResult.reason == RoomFailure.OUTCOME_UNKNOWN) ConnectionAdmissionOutcomeState.UNKNOWN
                    else ConnectionAdmissionOutcomeState.DENIED
                runtime?.settle(it, state, admissionResult.reason.toAdmissionReason())
            }
            RoomResult.Unknown -> finalRequest?.let {
                runtime?.settle(it, ConnectionAdmissionOutcomeState.UNKNOWN)
            }
            null -> finalRequest?.let {
                runtime?.settle(it, ConnectionAdmissionOutcomeState.DENIED, ConnectionAdmissionReason.IDENTITY_UNAVAILABLE)
            }
        }
        val success = admissionResult is RoomResult.Value
        if (success) { validatedResumeSlots.remove(connection); ticket?.registered = true; tickets.remove(connection); admittedConnections += connection }
        else {
            ticket?.cancel()
            ledger.revokeRegistration(ConnectionRef(ledger.room, connection))
        }
        success
    }
    override fun closed(connection: ConnectionId) = synchronized(lock) {
        authentication?.closed(connection)
        admittedConnections.remove(connection)
        validatedResumeSlots.remove(connection)
        resumeConnections.remove(connection)
        tickets.remove(connection)?.cancel()
        runtime?.disconnected(ConnectionRef(ledger.room, connection))
        if (resumeAuthority != null) resumeAuthority.closed(connection)
        else ledger.left(ConnectionRef(ledger.room, connection))
    }
    override fun authenticatedAccount(connection: ConnectionId) = authentication?.account(connection)
    override fun addExistingSlot(action: () -> Boolean): Boolean = ledger.addExistingSlot(action)
    private fun RoomFailure.toAdmissionReason(): ConnectionAdmissionReason = when (this) {
        RoomFailure.EXPIRED -> ConnectionAdmissionReason.EXPIRED
        RoomFailure.FULL, RoomFailure.LIMIT_REACHED -> ConnectionAdmissionReason.CAPACITY
        RoomFailure.STALE_ROOM, RoomFailure.STALE_CONNECTION -> ConnectionAdmissionReason.STALE
        RoomFailure.NOT_READY, RoomFailure.UNAVAILABLE -> ConnectionAdmissionReason.NOT_READY
        RoomFailure.UNSUPPORTED -> ConnectionAdmissionReason.UNSUPPORTED
        RoomFailure.NOT_AUTHORIZED -> ConnectionAdmissionReason.POLICY
        RoomFailure.OUTCOME_UNKNOWN, RoomFailure.FAILED -> ConnectionAdmissionReason.HANDLER_FAILED
        else -> ConnectionAdmissionReason.POLICY
    }
}
