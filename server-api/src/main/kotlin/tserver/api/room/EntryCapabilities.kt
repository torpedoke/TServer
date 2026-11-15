package tserver.api.room

import tserver.api.AuthenticatedAccount
import tserver.room.ConnectionIdentity
import tserver.room.ConnectionRef
import tserver.room.PoolId
import tserver.room.RoomFailure
import tserver.room.RoomResult

/** Read-only connection metadata; names and fingerprints remain client declarations. */
interface RoomConnectionIdentityCapability {
    fun identity(connection: ConnectionRef): ConnectionIdentity?
}

/**
 * Privileged capability: only explicitly selected trusted credential providers may consume it.
 * Constructing AuthenticatedAccount alone never authorizes a connection. The host binds a successful
 * assertion to this exact live ConnectionRef, validates fields, and owns expiry and revocation.
 */
interface RoomAuthenticationCapability {
    fun authenticate(connection: ConnectionRef, account: AuthenticatedAccount): RoomResult<Unit>
    fun account(connection: ConnectionRef): AuthenticatedAccount?
    fun forget(connection: ConnectionRef)
}

/** Bounded host-thread transfer operations. UNKNOWN must never be blindly replayed. */
interface RoomEntryRoutingCapability {
    fun route(connection: ConnectionRef, pool: PoolId): RoomEntryRouteState
    /** Java/JVM consumers need not reflect on the value-class-mangled Kotlin method. */
    fun routePool(connection: ConnectionRef, poolId: String): RoomEntryRouteState {
        val pool = try { PoolId(poolId) } catch (_: IllegalArgumentException) {
            return RoomEntryRouteState.Rejected(RoomFailure.INVALID_ARGUMENT)
        }
        return route(connection, pool)
    }
    fun state(connection: ConnectionRef): RoomEntryRouteState
    fun forget(connection: ConnectionRef)
}

sealed interface RoomEntryRouteState {
    data object Idle : RoomEntryRouteState
    data object InFlight : RoomEntryRouteState
    /** Redirect packet submitted, NOT evidence that the destination admitted the player. */
    data object Redirected : RoomEntryRouteState
    data class Rejected(val failure: RoomFailure?) : RoomEntryRouteState
    data object Unknown : RoomEntryRouteState
}
