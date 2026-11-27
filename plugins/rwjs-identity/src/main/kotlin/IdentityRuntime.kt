package tserver.plugins.extraction.identity

import tserver.api.*
import tserver.api.io.*
import tserver.api.room.*
import tserver.api.schedule.*
import tserver.plugins.extraction.contracts.IdentityContract
import java.nio.charset.CodingErrorAction
import java.nio.file.Files
import java.nio.file.Path
import java.util.UUID

/** Host-thread coordinator. File, HTTP and secret handling never execute on the host callback thread. */
internal class IdentityRuntime(
    private val context: PluginContext,
    private val target: CallbackTarget,
    private val nanoTime: () -> Long = System::nanoTime,
    private val nowSeconds: () -> Long = { System.currentTimeMillis() / 1000 },
    private val roomIdFactory: () -> String = { UUID.randomUUID().toString() },
    private val transportFactory: (IdentityConfiguration) -> IdentityTransport = ::HttpIdentityTransport,
    private val probeFactory: (IdentityConfiguration) -> ExpansionProbe = { DirectExpansionProbe(checkNotNull(it.directGamePort)) },
) : AutoCloseable {
    private companion object { val ACTIVE_WORK = setOf(TaskExecution.QUEUED, TaskExecution.RUNNING) }
    private enum class LoadState { IDLE, LOADING, LOADED, FAILED }
    private data class Live(val target: MessageTarget, val slot: Int, val name: String)
    private data class Revocation(val room: String, val connection: String)
    private val ledger = IdentityLedger()
    private val registrations = mutableListOf<Registration>()
    private val revocations = ArrayDeque<Revocation>()
    private var loadState = LoadState.IDLE
    private var nextConfigAttempt = nanoTime()
    @Volatile private var loadedConfiguration: IdentityConfiguration? = null
    private var transport: IdentityTransport? = null
    private var live = emptyMap<MessageTarget, Live>()
    private val readyNotified = mutableSetOf<MessageTarget>()
    private var snapshot: RoomViewSnapshot? = null
    private var room = roomIdFactory()
    private var leaseExpiresAt = 0L
    private var nextHeartbeat = nanoTime()
    private var heartbeatSerial = 0L
    private var heartbeatTicket: TaskTicket? = null
    private var reportedScope: MessageScope? = null
    private var rosterRunning = false
    private var rosterDirty = true
    private var publishedRevision = 0L
    private var revokeRunning = false
    private var revocationOverflow = false
    private var closed = false
    private var timer: ScheduledTicket? = null
    private var expansionProbe: ExpansionProbe? = null

    fun start() {
        registrations += context.commands.register(PluginCommand(
            name = "txjsid", description = "RWJS appearance identity bridge", access = CommandAccess.EVERYONE,
            phases = RoomPhase.entries.toSet(), arguments = listOf(
                TextArgument("operation", choices = setOf("hello", "prove", "clear")),
                TextArgument("value", optional = true, defaultValue = ""),
            ))) { call -> command(call); CommandResponse(ReplyStatus.ACCEPTED, "") }
        registrations += context.roomView.subscribe { next -> if (!closed) onSnapshot(next) }
        val submitted = context.scheduler.every(target, 1000) { tick() }
        timer = (submitted as? ScheduleSubmission.Accepted)?.ticket ?: error("Identity scheduler unavailable")
        (context.roomView.snapshot() as? RoomViewResult.Available)?.let { onSnapshot(it.snapshot) }
    }

    fun description(): IoValue = when {
        closed -> IdentityContract.description(false, "OWNER_CLOSED")
        loadedConfiguration == null -> IdentityContract.description(false, "CONFIGURATION_UNAVAILABLE")
        revocationOverflow -> IdentityContract.description(false, "REVOCATION_UNAVAILABLE")
        revocations.isNotEmpty() -> IdentityContract.description(false, "REVOCATION_PENDING")
        !ready() -> IdentityContract.description(false, "HEARTBEAT_UNAVAILABLE")
        else -> IdentityContract.description(true)
    }

    fun resolve(connectionId: String): IoValue {
        if (closed) return IdentityContract.unavailable()
        expireAttempts()
        if (!ready()) return IdentityContract.unavailable()
        val connection = live.values.singleOrNull { it.target.playerId == connectionId } ?: return IdentityContract.unverified()
        val attempt = ledger.attempt(connection.target) ?: return IdentityContract.unverified()
        val account = attempt.accountId ?: return IdentityContract.unverified()
        if (attempt.state != IdentityLedger.State.AUTHENTICATED) return IdentityContract.unverified()
        return IdentityContract.verified(connection.target.playerId, checkNotNull(loadedConfiguration).gameAppId, account, attempt.accountExpiresAt)
    }

    private fun command(call: CommandCall) {
        val actor = call.actor
        val actorTarget = actor?.target
        val current = actorTarget?.let(live::get)
        if (closed || !ready() || actor == null || current == null || actor.playerId != actorTarget.playerId || actor.slot != current.slot) {
            // The official client expects ACCEPTED with an empty reply on every command path.
            return
        }
        when (call.argument("operation")) {
            "hello" -> hello(actorTarget, current, call.argument("value").orEmpty())
            "prove" -> prove(actorTarget, call.argument("value").orEmpty())
            "clear" -> clear(actorTarget)
        }
    }

    private fun hello(target: MessageTarget, current: Live, nonce: String) {
        if (!nonce.matches(Regex("[0-9a-f]{32}"))) return
        val previousAccount = ledger.attempt(target)?.accountId
        val attempt = ledger.beginHello(target, current.slot, current.name, nonce, nanoTime()) ?: return
        if (previousAccount != null) queueRevocation(room, target.playerId)
        val platform = transport ?: return
        val tokenRoom = room
        submit({ platform.create(tokenRoom, target.playerId, nonce) }) { result ->
            if (!isCurrent(attempt, target, tokenRoom)) return@submit
            val value = (result as? IoResult.Completed)?.value as? IoValue.Record ?: return@submit ledger.rejected(attempt)
            val challenge = PlatformResponses.challenge(value.values, nowSeconds())
            if (challenge == null) { ledger.rejected(attempt); return@submit }
            ledger.created(attempt, challenge.id, challenge.observer, challenge.expiresAt)
            val message = RoomMessage("[RWJSID1] ${attempt.nonce} ${challenge.id} ${challenge.observer}", null, senderLabel = "RWJS-ID")
            val accepted = try { context.messages.toPlayer(target, message) is PluginMessageSubmission.Accepted }
                catch (_: Exception) { false }
            if (!accepted) ledger.rejected(attempt)
        }
    }

    private fun prove(target: MessageTarget, ticket: String) {
        if (!ticket.matches(Regex("[0-9a-f]{64}"))) return
        val attempt = ledger.attempt(target) ?: return
        val challenge = attempt.challenge ?: return
        if (!ledger.beginConsume(attempt, nowSeconds(), nanoTime())) return
        val platform = transport ?: return
        val tokenRoom = room
        // Mark consuming before submission: duplicate prove can never redeem a single-use ticket twice.
        submit({ platform.consume(challenge, ticket) }) { result ->
            if (!isCurrent(attempt, target, tokenRoom)) return@submit
            val value = (result as? IoResult.Completed)?.value as? IoValue.Record
            val account = value?.let { PlatformResponses.account(it.values, nowSeconds()) }
            if (account == null) {
                ledger.rejected(attempt)
                // The ticket may have been consumed even when delivery/outcome is unknown.
                queueRevocation(tokenRoom, target.playerId)
                return@submit
            }
            ledger.authenticated(attempt, account.id, account.expiresAt)
            rosterDirty = true
        }
    }

    private fun clear(target: MessageTarget) {
        if (ledger.remove(target) != null) queueRevocation(room, target.playerId)
    }

    private fun onSnapshot(next: RoomViewSnapshot) {
        val changedRoom = snapshot?.let { it.scope.sessionId != next.scope.sessionId || it.scope.instanceId != next.scope.instanceId } == true
        if (changedRoom) {
            ledger.revocableConnections().forEach { queueRevocation(room, it.playerId) }
            ledger.retain(emptySet(), nanoTime())
            readyNotified.clear()
            room = roomIdFactory(); leaseExpiresAt = 0; publishedRevision = 0
            rosterRunning = false
        }
        if (changedRoom || (expansionProbe != null && snapshot?.scope != next.scope &&
                (reportedScope != next.scope || heartbeatTicket != null))) {
            ++heartbeatSerial
            heartbeatTicket?.cancel(); heartbeatTicket = null
            nextHeartbeat = nanoTime()
        }
        val oldTargets = live.keys
        val eligible = next.connections.filter {
            it.remoteHuman && it.ai != true && it.target != null && it.slot in 0..999 &&
                IdentityContract.validConnectionId(it.playerId) &&
                it.name.orEmpty().length <= 256 && it.name.orEmpty().none(Char::isISOControl)
        }
        val unique = eligible.groupBy { it.target }.all { it.value.size == 1 } &&
            eligible.groupBy { it.playerId }.all { it.value.size == 1 } && eligible.groupBy { it.slot }.all { it.value.size == 1 }
        val nextLive = if (unique) eligible.associate { it.target!! to Live(it.target!!, it.slot, it.name.orEmpty()) } else emptyMap()
        ledger.revocableConnections().filter { it in oldTargets && it !in nextLive }
            .forEach { queueRevocation(room, it.playerId) }
        live = nextLive
        readyNotified.retainAll(nextLive.keys)
        ledger.retain(live.keys, nanoTime())
        snapshot = next
        rosterDirty = true
    }

    private fun queueRevocation(tokenRoom: String, connection: String) {
        if (closed) return
        if (revocations.size >= 256) { revocationOverflow = true; leaseExpiresAt = 0; return }
        if (revocations.none { it.room == tokenRoom && it.connection == connection }) revocations.addLast(Revocation(tokenRoom, connection))
        rosterDirty = true
    }

    private fun expireAttempts() {
        ledger.expire(nowSeconds(), nanoTime()).forEach { queueRevocation(room, it.playerId) }
    }

    private fun tick() {
        if (closed) return
        val now = nowSeconds()
        expireAttempts()
        if (leaseExpiresAt <= now) leaseExpiresAt = 0
        maybeLoadConfig()
        val platform = transport ?: return
        if (nanoTime() - nextHeartbeat >= 0 && heartbeatTicket?.snapshot()?.execution !in ACTIVE_WORK) {
            val view = snapshot
            val players = view?.connections?.count { it.remoteHuman && it.ai != true }?.coerceAtMost(256) ?: 0
            heartbeat(platform, view != null, players)
        }
        if (ready()) {
            notifyReadyConnections()
            if (rosterDirty && !rosterRunning) publish(platform)
        }
        if (!revokeRunning && revocations.isNotEmpty()) revoke(platform)
    }

    private fun notifyReadyConnections() {
        val notice = RoomMessage("已连接，支持玩家专属外观。", null, senderLabel = "RWJS-ID")
        for (connection in live.keys) {
            if (connection in readyNotified) continue
            val submission = try { context.messages.toPlayer(connection, notice) }
                catch (_: Exception) { continue }
            if (submission is PluginMessageSubmission.Accepted) readyNotified.add(connection)
        }
    }

    private fun maybeLoadConfig() {
        if (loadState == LoadState.LOADED || loadState == LoadState.LOADING || nanoTime() - nextConfigAttempt < 0) return
        loadState = LoadState.LOADING
        val work = ConfigWork(context.dataDirectory.resolve("uas-identity.properties"))
        val submission = try { context.io.submit(IoOptions(10_000, 4096), target.sink { result ->
            if (closed) return@sink
            if ((result as? IoResult.Completed)?.value == IoValue.Text("LOADED") && work.configuration != null) {
                val loaded = checkNotNull(work.configuration)
                loadedConfiguration = loaded
                transport = transportFactory(loaded)
                expansionProbe = if (loaded.reportsLoadedExpansion) probeFactory(loaded) else null
                loadState = LoadState.LOADED; nextHeartbeat = nanoTime(); rosterDirty = true
            } else {
                loadState = LoadState.FAILED; nextConfigAttempt = nanoTime() + 30_000_000_000L
                context.logger.warning("the-extraction identity: configuration unavailable; identity remains disabled")
            }
        }, work) } catch (_: Exception) { IoSubmission.Rejected(IoFailure.UNAVAILABLE) }
        if (submission is IoSubmission.Rejected) {
            loadState = LoadState.FAILED; nextConfigAttempt = nanoTime() + 30_000_000_000L
        }
    }

    private fun heartbeat(platform: IdentityTransport, available: Boolean, players: Int) {
        val serial = ++heartbeatSerial
        nextHeartbeat = nanoTime() + 6_000_000_000L
        val scope = snapshot?.scope
        val probe = expansionProbe
        var delivered = false
        // The optional Direct read (1 s) and platform HTTP (3 s connect / 5 s read) share this IO work.
        val submission = submit(if (probe != null) 10_000L else 6500L, {
            val digest = if (scope == null || probe == null) null else try {
                probe.digest(scope.sessionId, scope.generation)
            } catch (_: Exception) { null }
            platform.heartbeat(available, players, digest)
        }) { result ->
            if (closed || serial != heartbeatSerial || delivered) return@submit
            delivered = true
            heartbeatTicket = null
            val value = (result as? IoResult.Completed)?.value as? IoValue.Record
            val now = nowSeconds()
            val lease = value?.let { PlatformResponses.heartbeat(it.values, checkNotNull(loadedConfiguration), now) }
            leaseExpiresAt = lease?.expiresAt ?: 0
            val delay = if (lease == null) 6L else {
                reportedScope = scope
                rosterDirty = true
                minOf(lease.intervalSeconds, lease.expiresAt - now)
            }
            nextHeartbeat = nanoTime() + delay * 1_000_000_000L
        }
        if (!delivered) heartbeatTicket = (submission as? IoSubmission.Accepted)?.ticket
    }

    private fun publish(platform: IdentityTransport) {
        rosterRunning = true
        rosterDirty = false
        val tokenRoom = room
        val revision = ++publishedRevision
        val members = ledger.authenticatedAccounts().filter { it.target in live }
            .sortedBy { it.slot }.map { PlatformMember(it.connectionId, it.slot, it.name) }
        submit({ platform.publish(tokenRoom, revision, members); PlatformResponse(emptyMap()) }) {
            if (closed || tokenRoom != room) return@submit
            rosterRunning = false
            rosterDirty = rosterDirty || (it as? IoResult.Completed)?.value !is IoValue.Record
        }
    }

    private fun revoke(platform: IdentityTransport) {
        val item = revocations.firstOrNull() ?: return
        revokeRunning = true
        submit({ platform.revoke(item.room, item.connection); PlatformResponse(emptyMap()) }) {
            if (closed) return@submit
            revokeRunning = false
            if (revocations.firstOrNull() == item) {
                if ((it as? IoResult.Completed)?.value is IoValue.Record) revocations.removeFirst() else leaseExpiresAt = 0
            }
        }
    }

    private fun submit(action: () -> PlatformResponse, callback: (IoResult) -> Unit) = submit(6500, action, callback)

    private fun submit(timeoutMillis: Long, action: () -> PlatformResponse, callback: (IoResult) -> Unit): IoSubmission {
        val work = IoWork { signal ->
            try {
                if (signal.isCancellationRequested()) IoValue.Text("CANCELLED") else response(action().data)
            } catch (_: Exception) { IoValue.Text("UNAVAILABLE") }
        }
        val submission = try {
            context.io.submit(IoOptions(timeoutMillis, 65_536), target.sink(HostCallback(callback)), work)
        } catch (_: Exception) { IoSubmission.Rejected(IoFailure.UNAVAILABLE) }
        if (submission is IoSubmission.Rejected) callback(IoResult.Failed(submission.reason))
        return submission
    }

    private fun response(data: Map<String, IoValue>): IoValue = IoValue.Record(data)
    private fun ready(): Boolean = loadedConfiguration != null && !revocationOverflow &&
        revocations.isEmpty() && leaseExpiresAt > nowSeconds()
    private fun isCurrent(attempt: IdentityLedger.Attempt, target: MessageTarget, tokenRoom: String): Boolean =
        !closed && ready() && tokenRoom == room && target in live && ledger.attempt(target) === attempt

    override fun close() {
        if (closed) return
        closed = true
        timer?.close(); timer = null
        registrations.asReversed().forEach { it.close() }; registrations.clear()
        transport?.close(); transport = null
        heartbeatTicket?.cancel(); heartbeatTicket = null
        expansionProbe = null
        snapshot = null
        readyNotified.clear()
        loadedConfiguration = null
    }

    private class ConfigWork(val path: Path) : IoWork {
        @Volatile var configuration: IdentityConfiguration? = null
            private set
        override fun run(signal: CancellationSignal): IoValue = try {
            if (signal.isCancellationRequested()) return IoValue.Text("CANCELLED")
            val bytes = Files.newInputStream(path).use { it.readNBytes(16_385) }
            try {
                if (bytes.size > 16_384) return IoValue.Text("TOO_LARGE")
                val text = Charsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT)
                    .onUnmappableCharacter(CodingErrorAction.REPORT).decode(java.nio.ByteBuffer.wrap(bytes)).toString()
                configuration = IdentityConfiguration.parse(text)
                IoValue.Text("LOADED")
            } finally { bytes.fill(0) }
        } catch (_: Exception) { IoValue.Text("UNAVAILABLE") }
    }
}
