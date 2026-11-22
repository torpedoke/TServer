package tserver.launcher.entry

import tserver.launcher.cluster.RoomWire
import tserver.launcher.cluster.str
import com.google.gson.JsonObject
import tserver.api.AuthenticatedAccount
import tserver.api.room.RoomEntryRouteState
import tserver.api.room.RoomEntryRoutingCapability
import tserver.room.*
import java.time.Duration
import java.util.concurrent.CompletableFuture

/** Caller supplies compatible local workers; object identity denotes one worker lifetime. */
internal interface AuthenticatedRouteTarget {
    val room: RoomRef
    val endpoint: RedirectEndpoint
    fun available(): Boolean
    fun request(operation: String, body: JsonObject): CompletableFuture<JsonObject>
}

/** Poll-driven bounded ledger. Completion callbacks never send redirects. */
internal class AuthenticatedEntryTransfer(
    private val entry: RoomRef,
    private val targets: (PoolId) -> List<AuthenticatedRouteTarget>,
    private val accounts: (ConnectionRef) -> AuthenticatedAccount?,
    private val identities: (ConnectionRef) -> ConnectionIdentity?,
    private val transport: () -> ConnectionTransport?,
    private val nanoTime: () -> Long = System::nanoTime,
) : RoomEntryRoutingCapability, AutoCloseable {
    private class Candidate(val target: AuthenticatedRouteTarget) {
        val room = target.room
        var future: CompletableFuture<JsonObject>? = null
    }
    private class Route(val pool: PoolId, val account: AuthenticatedAccount, val identity: ConnectionIdentity) {
        var state: RoomEntryRouteState = RoomEntryRouteState.InFlight
        var candidates: List<Candidate>? = null
        var selected: Candidate? = null
        var ticket: CompletableFuture<JsonObject>? = null
        var endpoint: RedirectEndpoint? = null
        var started = 0L
        var sendUntil = 0L
        var renewAfter = 0L
        var terminal = false
    }
    private var closed = false
    private val routes = mutableMapOf<ConnectionRef, Route>()
    // Covers initialization/getters as well as request and transport callouts.
    private val busy = mutableSetOf<ConnectionRef>()
    private val ttl = Duration.ofSeconds(30).toNanos()
    private val sendBudget = ttl - Duration.ofSeconds(1).toNanos()

    @Synchronized override fun route(connection: ConnectionRef, pool: PoolId): RoomEntryRouteState = guarded(connection) {
        if (connection.room != entry) return@guarded rejected(RoomFailure.STALE_ROOM)
        var route = routes[connection]
        if (route == null) {
            if (routes.size >= MAX_ROUTES) return@guarded rejected(RoomFailure.LIMIT_REACHED)
            val account = accounts(connection) ?: return@guarded rejected(RoomFailure.NOT_AUTHORIZED)
            val identity = identities(connection) ?: return@guarded rejected(RoomFailure.STALE_CONNECTION)
            if (closed) return@guarded rejected(RoomFailure.UNAVAILABLE)
            route = Route(pool, account, identity)
            routes[connection] = route
        }
        if (route.pool != pool) return@guarded rejected(RoomFailure.INVALID_ARGUMENT)
        advance(connection, route, retry = true)
    }

    @Synchronized override fun state(connection: ConnectionRef): RoomEntryRouteState = guarded(connection) {
        if (connection.room != entry) return@guarded rejected(RoomFailure.STALE_ROOM)
        routes[connection]?.let { advance(connection, it, retry = false) } ?: RoomEntryRouteState.Idle
    }

    @Synchronized override fun forget(connection: ConnectionRef) {
        val route = routes.remove(connection) ?: return
        route.terminal = true
        route.endpoint = null
        // Cancellation cannot undo remote issuance. Late caller-owned futures are simply inert.
        route.ticket = null
        route.candidates = null
    }

    @Synchronized override fun close() {
        if (closed) return
        closed = true // Reentrant calls fail closed before any route is detached.
        val pending = routes.values.flatMap { route ->
            listOfNotNull(route.ticket) + route.candidates.orEmpty().mapNotNull { it.future }
        }
        routes.values.forEach { route ->
            finish(route, rejected(RoomFailure.UNAVAILABLE))
            route.candidates = null
            route.selected = null
        }
        routes.clear()
        // Cancel only after detaching every route; cancellation is not evidence of remote revocation.
        pending.forEach(::cancelAdvisory)
        // There are no completion callbacks, so replies after close cannot trigger a redirect.
    }

    private fun cancelAdvisory(future: CompletableFuture<JsonObject>) {
        try { future.cancel(false) } catch (_: RuntimeException) { /* best effort only */ }
    }

    private inline fun guarded(connection: ConnectionRef, block: () -> RoomEntryRouteState): RoomEntryRouteState {
        if (closed) return rejected(RoomFailure.UNAVAILABLE)
        if (!busy.add(connection)) return RoomEntryRouteState.InFlight
        return try {
            val result = block()
            if (closed) rejected(RoomFailure.UNAVAILABLE) else result
        } catch (_: Exception) {
            if (closed) rejected(RoomFailure.UNAVAILABLE) else
                routes[connection]?.let { finish(it, RoomEntryRouteState.Unknown) } ?: RoomEntryRouteState.Unknown
        } finally { busy.remove(connection) }
    }

    private fun rejected(failure: RoomFailure) = RoomEntryRouteState.Rejected(failure)
    private fun finish(route: Route, state: RoomEntryRouteState): RoomEntryRouteState {
        route.state = state
        route.terminal = true
        route.endpoint = null
        route.ticket = null
        route.candidates?.forEach { it.future = null }
        return state
    }
    private fun active(connection: ConnectionRef, route: Route) = !closed && routes[connection] === route && !route.terminal
    private fun valid(connection: ConnectionRef, route: Route): Boolean {
        if (!active(connection, route)) return false
        val account = accounts(connection)
        val identity = identities(connection)
        val source = transport()
        val failure = when {
            account != route.account -> RoomFailure.NOT_AUTHORIZED
            identity != route.identity -> RoomFailure.STALE_CONNECTION
            source != null && source.connection(connection)?.ref != connection -> RoomFailure.STALE_CONNECTION
            else -> null
        }
        if (!active(connection, route)) return false
        if (failure != null) { finish(route, rejected(failure)); return false }
        return true
    }
    private fun body(route: Route) = RoomWire.obj(
        "accountId" to route.account.accountId, "provider" to route.account.provider,
        "subject" to route.account.subject, "name" to route.identity.name,
        "fingerprint" to route.identity.clientFingerprint,
    )
    private fun present(candidate: Candidate, current: List<AuthenticatedRouteTarget>) =
        candidate.target.room == candidate.room && current.any { it === candidate.target && it.room == candidate.room }

    private fun advance(connection: ConnectionRef, route: Route, retry: Boolean): RoomEntryRouteState {
        // Revocation/metadata changes also invalidate a previously published terminal state.
        if (route.terminal) {
            if (accounts(connection) != route.account) route.state = rejected(RoomFailure.NOT_AUTHORIZED)
            else if (identities(connection) != route.identity ||
                transport()?.let { it.connection(connection)?.ref != connection } == true)
                route.state = rejected(RoomFailure.STALE_CONNECTION)
            return route.state
        }
        if (!valid(connection, route)) return route.state
        val current = targets(route.pool)
        if (!active(connection, route)) return route.state
        val selected = route.selected
        if (selected != null) {
            if (!present(selected, current)) return finish(route, rejected(RoomFailure.STALE_ROOM))
            val future = route.ticket
            if (future != null) {
                if (!future.isDone) {
                    if (nanoTime() - route.started >= ttl) return finish(route, RoomEntryRouteState.Unknown)
                    route.state = if (selected.target.available()) RoomEntryRouteState.InFlight else rejected(RoomFailure.NOT_READY)
                    return route.state
                }
                route.ticket = null // Claim once, before any external dependency can reenter.
                val reply = try { future.getNow(null) } catch (_: Exception) { null }
                val failure = reply?.let(::failure)
                if (failure != null) {
                    if (failure == RoomFailure.OUTCOME_UNKNOWN) return finish(route, RoomEntryRouteState.Unknown)
                    route.state = rejected(failure)
                    if (failure == RoomFailure.STALE_ROOM) return finish(route, route.state)
                    return route.state
                }
                if (reply == null || reply.str("status") != "VALUE") return finish(route, RoomEntryRouteState.Unknown)
                route.renewAfter = nanoTime() + ttl
                route.endpoint = selected.target.endpoint.copy(query = reply.getAsJsonObject("value").str("ticket"))
            } else if (!retry) return route.state
            if (!valid(connection, route)) return route.state
            if (!selected.target.available()) return rejected(RoomFailure.NOT_READY).also { route.state = it }
            if (route.endpoint != null && nanoTime() - route.sendUntil >= 0) {
                if (nanoTime() - route.renewAfter < 0) return rejected(RoomFailure.NOT_READY).also { route.state = it }
                route.endpoint = null // Definitely unsent AND conservatively expired at the authority.
            }
            if (route.endpoint != null) return redirect(connection, route, selected)
            return issue(connection, route, selected)
        }
        if (route.candidates == null) {
            if (!retry) return route.state
            if (current.size > MAX_CANDIDATES) return finish(route, rejected(RoomFailure.LIMIT_REACHED))
            if (current.isEmpty()) return rejected(RoomFailure.NOT_READY).also { route.state = it }
            if (current.map { it.room }.distinct().size != current.size)
                return finish(route, rejected(RoomFailure.KEY_CONFLICT))
            if (current.any { !it.available() }) return rejected(RoomFailure.NOT_READY).also { route.state = it }
            val candidates = current.map(::Candidate)
            route.candidates = candidates
            route.started = nanoTime()
            route.state = RoomEntryRouteState.InFlight
            for (candidate in candidates) {
                if (!valid(connection, route)) return route.state
                val future = candidate.target.request("auth-probe", body(route))
                if (!active(connection, route)) {
                    cancelAdvisory(future)
                    return route.state
                }
                candidate.future = future
            }
            return route.state
        }
        val candidates = requireNotNull(route.candidates)
        // Do not ignore a newly discovered worker that might own the original participant.
        if (current.size != candidates.size || candidates.any { !present(it, current) })
            return finish(route, rejected(RoomFailure.STALE_ROOM))
        if (nanoTime() - route.started >= ttl) return finish(route, RoomEntryRouteState.Unknown)
        if (candidates.any { it.future?.isDone != true }) return RoomEntryRouteState.InFlight
        val reconnect = mutableListOf<Candidate>()
        val fresh = mutableListOf<Candidate>()
        var refusal: RoomFailure? = null
        for (candidate in candidates) {
            val reply = try { candidate.future!!.getNow(null) } catch (_: Exception) { null }
            if (reply == null) return finish(route, RoomEntryRouteState.Unknown)
            val failure = failure(reply)
            if (failure != null) {
                if (failure == RoomFailure.OUTCOME_UNKNOWN) return finish(route, RoomEntryRouteState.Unknown)
                // Transient unavailability is not proof that the original participant is absent.
                if (failure == RoomFailure.NOT_READY || failure == RoomFailure.UNAVAILABLE) {
                    route.candidates = null // Explicit no-ticket rejection; a later probe is safe.
                    return rejected(failure).also { route.state = it }
                }
                if (failure == RoomFailure.STALE_ROOM) return finish(route, rejected(failure))
                refusal = failure
            } else if (reply.str("status") == "VALUE") {
                when (reply.getAsJsonObject("value").str("kind")) {
                    "BOUND" -> return finish(route, rejected(RoomFailure.NOT_AUTHORIZED))
                    "RECONNECT" -> reconnect += candidate
                    "NEW" -> fresh += candidate
                    else -> return finish(route, RoomEntryRouteState.Unknown)
                }
            } else return finish(route, RoomEntryRouteState.Unknown)
        }
        if (reconnect.size > 1) return finish(route, rejected(RoomFailure.KEY_CONFLICT))
        val chosen = reconnect.singleOrNull() ?: fresh.firstOrNull()
            ?: return finish(route, rejected(refusal ?: RoomFailure.NOT_READY))
        route.selected = chosen
        candidates.forEach { it.future = null }
        if (!valid(connection, route)) return route.state
        if (!chosen.target.available()) return rejected(RoomFailure.NOT_READY).also { route.state = it }
        return issue(connection, route, chosen)
    }

    private fun failure(reply: JsonObject): RoomFailure? = RoomFailure.entries.firstOrNull { it.name == reply.str("status") }

    private fun issue(connection: ConnectionRef, route: Route, selected: Candidate): RoomEntryRouteState {
        if (!valid(connection, route)) return route.state
        route.state = RoomEntryRouteState.InFlight
        route.started = nanoTime()
        route.sendUntil = route.started + sendBudget
        // An exception may occur after issuance; never blindly replay it.
        val future = selected.target.request("auth-ticket", body(route))
        if (active(connection, route)) route.ticket = future else cancelAdvisory(future)
        return route.state
    }

    private fun redirect(connection: ConnectionRef, route: Route, selected: Candidate): RoomEntryRouteState {
        if (!valid(connection, route)) return route.state
        if (!present(selected, targets(route.pool))) return finish(route, rejected(RoomFailure.STALE_ROOM))
        if (!selected.target.available() || nanoTime() - route.sendUntil >= 0)
            return rejected(RoomFailure.NOT_READY).also { route.state = it }
        val source = transport() ?: return rejected(RoomFailure.NOT_READY).also { route.state = it }
        if (!valid(connection, route)) return route.state
        route.state = RoomEntryRouteState.InFlight
        val result = source.redirect(connection, requireNotNull(route.endpoint))
        if (!active(connection, route)) return route.state
        return when (result) {
            RedirectSubmission.Submitted -> finish(route, RoomEntryRouteState.Redirected)
            RedirectSubmission.Unknown -> finish(route, RoomEntryRouteState.Unknown)
            is RedirectSubmission.Rejected -> if (result.reason == RoomFailure.OUTCOME_UNKNOWN)
                finish(route, RoomEntryRouteState.Unknown)
            else rejected(result.reason).also { route.state = it }
        }
    }

    private companion object {
        const val MAX_CANDIDATES = 64
        const val MAX_ROUTES = 1024
    }
}
