package tserver.runtime.auth

import tserver.game.*
import tserver.room.ConnectionId

/** Host-only authentication authority; all methods bounded and local on network threads. */
interface RegistrationAuthentication {
    /** Claims a one-use ticket for this exact connection. Null means accepted, not yet registered. */
    fun claim(attempt: RegistrationAttempt): String?
    fun valid(connection: ConnectionId): Boolean
    fun reconnect(connection: ConnectionId): Boolean
    fun account(connection: ConnectionId): AuthenticatedPlayerAccount?
    fun validateSlot(connection: ConnectionId, slot: Int?): Boolean
    fun registered(connection: ConnectionId): Boolean
    fun closed(connection: ConnectionId)
}
