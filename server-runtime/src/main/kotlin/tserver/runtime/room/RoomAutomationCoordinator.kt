package tserver.runtime.room

import tserver.api.*
import tserver.game.*
import tserver.runtime.GameSession
import tserver.runtime.plugin.rethrowFatalPluginError
import java.util.ArrayDeque
import java.util.logging.Logger

/** One session owner; collect first, execute lobby writes, then lifecycle after native requests. */
internal class RoomAutomationCoordinator(
    private val session: GameSession,
    selection: RoomWriteSelection = RoomWriteSelection(),
    private val maxRequests: Int = 256,
    private val perLeaseRequests: Int = 128,
    private val maxReceipts: Int = 256,
    private val executionBudgetNanos: Long = 100_000_000L,
    private val nanoTime: () -> Long = System::nanoTime,
) {
    private val thread = Thread.currentThread()
    private val logger = Logger.getLogger(javaClass.name)
    private var writers = selection
    private var phase = Phase.IDLE
    private var boundary = 0L
    private var sequence = 0L
    private var base: MatchSnapshot? = null
    private var expected: MatchSnapshot? = null
    private val requests = mutableListOf<Request>()
    private val blocked = mutableSetOf<Lease>()
    private var lobbyFailure = false
    private var uncertainScope: MessageScope? = null
    private val leases = mutableSetOf<Lease>()
    private enum class Phase { IDLE, OBSERVE, LOBBY, LIFECYCLE }
    val collecting: Boolean get() = phase == Phase.OBSERVE
    val idle: Boolean get() = phase == Phase.IDLE

    fun startBlock(report: EngineReport): String? = when {
        collecting -> "OBSERVATION_READ_ONLY"
        !idle && lobbyFailure -> "LOBBY_WRITES_NOT_CONFIRMED"
        uncertainScope?.let { it.phase == RoomPhase.LOBBY && it.sessionId == report.sessionId.value &&
            it.generation == report.generation.value } == true -> "SCOPE_EXECUTION_UNCERTAIN"
        else -> null
    }

    init { require(maxRequests > 0 && perLeaseRequests > 0 && maxReceipts > 0 && executionBudgetNanos > 0) }

    fun configure(selection: RoomWriteSelection) {
        checkThread(); check(phase == Phase.IDLE && leases.isEmpty() && boundary == 0L) { "Lobby writers must be selected before plugin activation" }
        writers = selection
    }

    inner class Lease(val owner: String, private val active: () -> Boolean) {
        private var revoked = false
        private val results = ArrayDeque<AutomationExecutionResult>()
        private var dropped: Long? = null
        private var lastRefusal: String? = null
        private var lastOutcome: Pair<String, Long>? = null
        var lastStart: AutomationExecutionResult? = null
            private set
        fun live(): Boolean = !revoked && try { active() } catch (error: Throwable) {
            rethrowFatalPluginError(error); false
        }
        fun revoke() { checkThread(); revoked = true; leases.remove(this); discard(this, "OWNER_CLOSED") }
        fun drain(): AutomationExecutionBatch {
            checkThread()
            val batch = AutomationExecutionBatch(results.sortedBy { it.sequence }, dropped)
            results.clear(); dropped = null
            return batch
        }
        fun record(value: AutomationExecutionResult) {
            if (value.kind == AutomationOperationKind.START) lastStart = value
            while (results.size >= maxReceipts) {
                val removed = results.removeFirst().sequence
                dropped = maxOf(dropped ?: removed, removed)
            }
            results.addLast(value)
        }
        fun shouldLog(code: String): Boolean {
            val now = nanoTime()
            val previous = lastOutcome
            if (previous?.first == code && now - previous.second < 30_000_000_000L) return false
            lastOutcome = code to now
            return true
        }
        fun refused(code: String) {
            if (lastRefusal != code) logger.warning("Plugin automation rejected: owner=$owner code=$code")
            lastRefusal = code
        }
    }

    fun lease(owner: String, active: () -> Boolean): Lease {
        checkThread()
        return Lease(owner, active).also { leases += it }
    }

    fun begin(snapshot: MatchSnapshot) {
        checkThread(); check(phase == Phase.IDLE) { "Automation boundary cannot reenter" }
        phase = Phase.OBSERVE; boundary++
        base = freeze(snapshot); expected = base
        requests.clear(); blocked.clear(); lobbyFailure = false
    }

    fun originalFactsCurrent(): Boolean = collecting && base?.let { sameFacts(it, session.snapshot()) } == true

    fun submitLobby(lease: Lease, scope: MessageScope, action: LobbyAction, current: () -> Boolean): LobbyAutomationResult {
        checkThread()
        if (!collecting || !lease.live() || lease in blocked) return LobbyAutomationResult.STALE
        if (uncertainScope == scope) { lease.refused("SCOPE_EXECUTION_UNCERTAIN"); return LobbyAutomationResult.CONFLICT }
        val teams = action is LobbyAction.SetTeam || action is LobbyAction.MovePlayer ||
            action is LobbyAction.UpdateSettings && action.patch.teamsLocked != null
        val settings = action is LobbyAction.UpdateSettings && action.patch.copy(teamsLocked = null) != LobbySettingsPatch()
        if (teams && writers.teams != lease.owner || settings && writers.settings != lease.owner) {
            lease.refused(if (teams && writers.teams == null || settings && writers.settings == null)
                "WRITE_DOMAIN_UNSELECTED" else "WRITE_DOMAIN_NOT_OWNER")
            return LobbyAutomationResult.NOT_ALLOWED
        }
        if (!session.validLobbyArguments(action)) return LobbyAutomationResult.INVALID_ARGUMENT
        val raw = base ?: return LobbyAutomationResult.STALE
        val target = when (action) {
            is LobbyAction.SetTeam -> action.player
            is LobbyAction.MovePlayer -> action.player
            else -> null
        }
        val destination = (action as? LobbyAction.MovePlayer)?.position as? LobbyPosition.Slot
        if (destination != null && raw.players.any { it.id != target && it.slot == destination.index }) return LobbyAutomationResult.CONFLICT
        if (action is LobbyAction.SetTeam && raw.players.singleOrNull { it.id == target }?.spectator == true)
            return LobbyAutomationResult.CONFLICT
        if (action is LobbyAction.UpdateSettings && settings && raw.lobbySettings == null)
            return LobbyAutomationResult.UNAVAILABLE
        // Bind even a legacy request without expectedSlot to the sampled identity/location.
        val originalSlot = target?.let { id -> raw.players.singleOrNull { it.id == id }?.slot }
        val guarded = when (action) {
            is LobbyAction.SetTeam -> action.copy(expectedSlot = action.expectedSlot ?: originalSlot)
            is LobbyAction.MovePlayer -> action.copy(expectedSlot = action.expectedSlot ?: originalSlot, allowSwap = false)
            else -> action
        }
        if (!enqueue(lease, scope, kind(guarded), guarded, null, current)) return LobbyAutomationResult.CONFLICT
        return LobbyAutomationResult.ACCEPTED
    }

    fun submitStart(lease: Lease, scope: MessageScope, current: () -> Boolean): RoomStartResult =
        if (enqueue(lease, scope, AutomationOperationKind.START, null, null, current)) RoomStartResult.ACCEPTED else RoomStartResult.FAILED

    fun submitReturn(lease: Lease, scope: MessageScope, delay: Int, current: () -> Boolean): RoomReturnResult {
        if (delay !in 0..3600) return RoomReturnResult.INVALID_ARGUMENT
        val existing = requests.firstOrNull { !it.done && it.lease === lease && it.kind == AutomationOperationKind.RETURN_TO_LOBBY && it.scope == scope }
        if (existing != null) return if (existing.delay == delay) RoomReturnResult.ACCEPTED else RoomReturnResult.WRONG_PHASE
        return if (enqueue(lease, scope, AutomationOperationKind.RETURN_TO_LOBBY, null, delay, current)) RoomReturnResult.ACCEPTED
            else RoomReturnResult.FAILED
    }

    private fun enqueue(lease: Lease, scope: MessageScope, kind: AutomationOperationKind, action: LobbyAction?, delay: Int?, current: () -> Boolean): Boolean {
        checkThread()
        if (!collecting || !lease.live() || lease in blocked || !current()) return false
        if (uncertainScope == scope) { lease.refused("SCOPE_EXECUTION_UNCERTAIN"); return false }
        if (requests.size >= maxRequests || requests.count { it.lease === lease } >= perLeaseRequests) {
            lease.refused("BOUNDARY_QUEUE_FULL"); return false
        }
        requests += Request(++sequence, lease, scope, kind, action, delay, current)
        return true
    }

    fun discard(lease: Lease, code: String = "CALLBACK_FAILED") {
        checkThread()
        requests.filter { it.lease === lease && !it.done }.forEach {
            if (it.action != null) lobbyFailure = true
            finish(it, AutomationExecutionState.REJECTED, code)
        }
        blocked += lease
    }

    fun executeLobby() {
        checkThread(); check(phase == Phase.OBSERVE); phase = Phase.LOBBY
        val started = nanoTime()
        for (request in requests.filter { it.action != null && !it.done }) {
            if (nanoTime() - started >= executionBudgetNanos) { reject(request, "EXECUTION_BUDGET_EXCEEDED"); continue }
            if (!canExecute(request)) continue
            if (!fresh()) { reject(request, "STALE_FACTS"); continue }
            val before = requireNotNull(expected)
            val action = requireNotNull(request.action)
            val target = when (action) {
                is LobbyAction.SetTeam -> action.player to action.expectedSlot
                is LobbyAction.MovePlayer -> action.player to action.expectedSlot
                else -> null
            }
            if (target != null && before.players.none { it.id == target.first && it.connected &&
                    (target.second == null || it.slot == target.second) }) {
                reject(request, "REQUEST_PRECONDITION_CHANGED"); continue
            }
            val result = try {
                session.applyLobbyAction(LobbyRequest(RoomActor.Server, before.generation, requireNotNull(request.action)))
            } catch (error: Throwable) {
                unknown(request, "EXECUTION_EXCEPTION"); rethrowFatalPluginError(error); continue
            }
            if (result is OperationResult.Rejected) {
                if (definitelyUnsubmitted(result)) reject(request, result.detail?.code?.name ?: result.reason.name)
                else unknown(request, result.detail?.code?.name ?: result.reason.name)
                continue
            }
            val observed = try { freeze(session.snapshot()) } catch (error: Throwable) {
                unknown(request, "CONFIRMATION_UNAVAILABLE"); rethrowFatalPluginError(error); continue
            }
            val sameScope = try { request.current() } catch (error: Throwable) { rethrowFatalPluginError(error); false }
            if (sameScope && confirmed(before, observed, requireNotNull(request.action))) {
                expected = observed
                finish(request, AutomationExecutionState.CONFIRMED, "LOBBY_EFFECT_OBSERVED")
            } else unknown(request, "LOBBY_EFFECT_UNCONFIRMED")
        }
    }

    fun executeLifecycle() {
        checkThread(); check(phase == Phase.LOBBY); phase = Phase.LIFECYCLE
        val pending = requests.filter { it.action == null && !it.done }
        val live = pending.filter { canExecute(it) }
        // Ambiguous lifecycle owners do not win by registration or callback order.
        if (live.size > 1 && live.any { it.kind != AutomationOperationKind.START }) {
            live.forEach { reject(it, "LIFECYCLE_REQUEST_CONFLICT") }
        } else if (live.isNotEmpty()) {
            if (lobbyFailure || !fresh()) live.forEach { reject(it, if (lobbyFailure) "LOBBY_WRITES_NOT_CONFIRMED" else "STALE_FACTS") }
            else {
                val first = live.first()
                val result = try {
                    if (first.kind == AutomationOperationKind.START) session.startMatch {
                        live.any { it.lease.live() && it.current() } && fresh()
                    }
                    else session.requestAutomaticReturn(first.lease.owner, first.scope, requireNotNull(first.delay)) { first.lease.live() && first.current() }
                } catch (error: Throwable) {
                    live.forEach { unknown(it, "EXECUTION_EXCEPTION") }; rethrowFatalPluginError(error); null
                }
                if (result == OperationResult.Accepted) live.forEach { finish(it, AutomationExecutionState.SUBMITTED,
                    if (it.kind == AutomationOperationKind.START) "START_SUBMITTED" else "LIFECYCLE_PLAN_ACCEPTED") }
                else if (result is OperationResult.Rejected) live.forEach {
                    if (definitelyUnsubmitted(result)) reject(it, result.detail?.code?.name ?: result.reason.name)
                    else unknown(it, result.detail?.code?.name ?: result.reason.name)
                }
            }
        }
        end()
    }

    fun abort(code: String = "BOUNDARY_ABORTED") {
        checkThread()
        requests.filter { !it.done }.forEach { finish(it, AutomationExecutionState.REJECTED, code) }
        end()
    }

    private fun end() { requests.clear(); base = null; expected = null; blocked.clear(); phase = Phase.IDLE }
    private fun canExecute(request: Request): Boolean {
        if (request.done) return false
        if (request.lease in blocked) { reject(request, "PRIOR_REQUEST_FAILED"); return false }
        val active = try { request.lease.live() && request.current() } catch (error: Throwable) { rethrowFatalPluginError(error); false }
        if (!active) { reject(request, "CONTEXT_REVOKED"); return false }
        return true
    }
    private fun fresh(): Boolean = try { expected?.let { sameFacts(it, session.snapshot()) } == true } catch (_: Exception) { false }
    private fun reject(request: Request, code: String) {
        blocked += request.lease
        if (request.action != null) lobbyFailure = true
        finish(request, AutomationExecutionState.REJECTED, code)
    }
    private fun unknown(request: Request, code: String) {
        uncertainScope = request.scope
        blocked.addAll(leases); lobbyFailure = true
        finish(request, AutomationExecutionState.UNKNOWN, code)
    }
    private fun finish(request: Request, state: AutomationExecutionState, code: String) {
        if (request.done) return
        request.done = true
        request.lease.record(AutomationExecutionResult(request.sequence, boundary, request.scope, request.kind, state, code))
        if ((state == AutomationExecutionState.UNKNOWN || state == AutomationExecutionState.REJECTED) && request.lease.shouldLog(code))
            logger.warning("Plugin automation result: owner=${request.lease.owner} boundary=$boundary sequence=${request.sequence} kind=${request.kind} state=$state code=$code")
    }
    private fun definitelyUnsubmitted(result: OperationResult.Rejected): Boolean =
        result.toRoomRequestResult() is RoomRequestResult.Rejected

    private fun confirmed(before: MatchSnapshot, after: MatchSnapshot, action: LobbyAction): Boolean {
        if (before.sessionId != after.sessionId || before.generation != after.generation) return false
        return when (action) {
            is LobbyAction.SetTeam -> sameFacts(before.copy(players = before.players.map {
                if (it.id == action.player) it.copy(team = action.team) else it
            }), after)
            is LobbyAction.MovePlayer -> {
                if (before.players.none { it.id == action.player }) return false
                val moved = after.players.singleOrNull { it.id == action.player } ?: return false
                val destination = action.position as? LobbyPosition.Slot
                val locationMatches = if (destination == null) moved.spectator == true
                    else moved.slot == destination.index && moved.spectator != true
                // Without an explicit team, the engine may assign a normal team on leaving spectator.
                val teamMatches = destination == null || action.team == null || moved.team == action.team
                locationMatches && teamMatches && sameFacts(before.copy(players = before.players.map {
                    if (it.id == action.player) it.copy(slot = moved.slot, team = moved.team, spectator = moved.spectator) else it
                }), after)
            }
            is LobbyAction.UpdateSettings -> {
                val patch = action.patch
                val hasSettings = patch.copy(teamsLocked = null) != LobbySettingsPatch()
                if (hasSettings && before.lobbySettings == null) return false
                val settings = before.lobbySettings?.let { old -> old.copy(
                    map = patch.map ?: old.map, aiDifficulty = patch.aiDifficulty ?: old.aiDifficulty,
                    startingUnits = patch.startingUnits ?: old.startingUnits, fog = patch.fog ?: old.fog,
                    startingCredits = when (patch.startingCredits) {
                        StartingCredits.Default -> StartingCredits.Preset(0)
                        else -> patch.startingCredits ?: old.startingCredits
                    },
                    incomeMultiplier = patch.incomeMultiplier ?: old.incomeMultiplier,
                    noNukes = patch.noNukes ?: old.noNukes, sharedControl = patch.sharedControl ?: old.sharedControl,
                ) }
                sameFacts(before.copy(lobbySettings = settings, teamsLocked = patch.teamsLocked ?: before.teamsLocked), after)
            }
            else -> false
        }
    }

    private fun kind(action: LobbyAction): AutomationOperationKind = when (action) {
        is LobbyAction.SetTeam -> AutomationOperationKind.SET_TEAM
        is LobbyAction.MovePlayer -> AutomationOperationKind.MOVE_PLAYER
        else -> AutomationOperationKind.UPDATE_SETTINGS
    }
    private fun freeze(snapshot: MatchSnapshot): MatchSnapshot = snapshot.copy(players = snapshot.players.toList())
    private fun sameFacts(a: MatchSnapshot, b: MatchSnapshot): Boolean = a.sessionId == b.sessionId && a.generation == b.generation &&
        normalizedSettings(a.lobbySettings) == normalizedSettings(b.lobbySettings) && a.teamsLocked == b.teamsLocked && members(a) == members(b)
    private fun normalizedSettings(settings: LobbySettings?) = settings?.let {
        if (it.startingCredits == StartingCredits.Default) it.copy(startingCredits = StartingCredits.Preset(0)) else it
    }
    private fun members(snapshot: MatchSnapshot) = snapshot.players.map { it.copy(name = null, pingMillis = null, matchState = null, clientFingerprint = null) }
        .sortedWith(compareBy({ it.id.value }, { it.joinSequence }, { it.slot }))
    private fun checkThread() { check(Thread.currentThread() === thread) { "Automation coordinator requires the room owner thread" } }
    private class Request(val sequence: Long, val lease: RoomAutomationCoordinator.Lease, val scope: MessageScope,
        val kind: AutomationOperationKind, val action: LobbyAction?, val delay: Int?, val current: () -> Boolean, var done: Boolean = false)
}
