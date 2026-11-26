package tserver.plugins.extraction.listing

import tserver.api.*
import tserver.api.io.*
import tserver.api.room.*
import tserver.api.schedule.*
import java.nio.charset.CodingErrorAction
import java.nio.file.Files
import java.nio.file.Path

/**
 * Host-thread coordinator for the room-list lease. File and secret handling never execute on the host callback
 * thread, and this runtime owns no identity, roster or match state: a listing failure cannot gate a match.
 * All cadence and lease-warning deadlines use the monotonic clock.
 */
internal class ListingRuntime(
    private val context: PluginContext,
    private val target: CallbackTarget,
    private val nanoTime: () -> Long = System::nanoTime,
    private val transportFactory: (ListingConfiguration) -> ListingTransport = ::HttpListingTransport,
) : AutoCloseable {
    private enum class LoadState { IDLE, LOADING, LOADED, FAILED }
    private val registrations = mutableListOf<Registration>()
    private var loadState = LoadState.IDLE
    private var nextConfigAttempt = nanoTime()
    private var transport: ListingTransport? = null
    private var roomScope: MessageScope? = null
    private var scopeEpoch = 0L
    private var closed = false
    private var timer: ScheduledTicket? = null
    private var leaseDeadline = 0L
    private var nextHeartbeat = nanoTime()
    private var ticket: TaskTicket? = null
    private var serial = 0L
    private var expiredWarning = false
    private val warnedStatuses = mutableSetOf<Int>()

    fun start() {
        registrations += context.roomView.subscribe { next -> if (!closed) onSnapshot(next) }
        val submitted = context.scheduler.every(target, 1000) { tick() }
        timer = (submitted as? ScheduleSubmission.Accepted)?.ticket ?: error("Listing scheduler unavailable")
        (context.roomView.snapshot() as? RoomViewResult.Available)?.let { onSnapshot(it.snapshot) }
    }

    private fun onSnapshot(next: RoomViewSnapshot) {
        val previous = roomScope
        roomScope = next.scope
        if (previous?.sessionId != next.scope.sessionId || previous.instanceId != next.scope.instanceId) {
            ++scopeEpoch
            ticket?.cancel(); ticket = null
            resetLease()
            sendIfDue()
        }
    }

    private fun resetLease() {
        nextHeartbeat = nanoTime()
        leaseDeadline = nextHeartbeat + 120_000_000_000L
        expiredWarning = false
        warnedStatuses.clear()
    }

    private fun tick() {
        if (closed) return
        maybeLoadConfig()
        if (transport == null) return
        if (!expiredWarning && nanoTime() - leaseDeadline > 0) {
            expiredWarning = true
            context.logger.warning("the-extraction listing: no successful renewal for 120 seconds")
        }
        sendIfDue()
    }

    private fun sendIfDue() {
        val platform = transport ?: return
        if (nanoTime() - nextHeartbeat < 0) return
        val running = ticket?.snapshot()?.execution
        if (running == TaskExecution.QUEUED || running == TaskExecution.RUNNING) return
        val epoch = scopeEpoch
        val attempt = ++serial
        nextHeartbeat = nanoTime() + 10_000_000_000L // recover a lost completion after the IO budget
        val work = HeartbeatWork(platform)
        var delivered = false
        fun complete(result: IoResult) {
            if (closed || epoch != scopeEpoch || serial != attempt || delivered) return
            delivered = true
            ticket = null
            val outcome = if ((result as? IoResult.Completed)?.value == IoValue.Bool(true)) work.outcome else ListingOutcome.Unavailable
            val delay = when (outcome) {
                is ListingOutcome.Ok -> {
                    if (expiredWarning) context.logger.info("the-extraction listing: room-list lease recovered")
                    expiredWarning = false
                    warnedStatuses.clear()
                    leaseDeadline = nanoTime() + 120_000_000_000L
                    outcome.intervalSeconds?.takeIf { it in 1..120 } ?: 30L
                }
                is ListingOutcome.HttpStatus -> when (outcome.status) {
                    429 -> outcome.retryAfterSeconds ?: 30L
                    400, 401, 403, 404, 409 -> {
                        if (warnedStatuses.add(outcome.status)) context.logger.warning("the-extraction listing: HTTP "+outcome.status)
                        60L
                    }
                    else -> 6L
                }
                ListingOutcome.Unavailable -> 6L
            }
            nextHeartbeat = nanoTime() + delay.coerceIn(1L, Long.MAX_VALUE / 1_000_000_000L) * 1_000_000_000L
        }
        val result = try { context.io.submit(IoOptions(9000, 128), target.sink(::complete), work) }
            catch (_: Exception) { IoSubmission.Rejected(IoFailure.UNAVAILABLE) }
        when (result) {
            is IoSubmission.Rejected -> complete(IoResult.Failed(result.reason))
            is IoSubmission.Accepted -> if (!delivered) ticket = result.ticket
        }
    }

    private class HeartbeatWork(private val platform: ListingTransport) : IoWork {
        @Volatile var outcome: ListingOutcome = ListingOutcome.Unavailable
            private set
        override fun run(signal: CancellationSignal): IoValue {
            if (!signal.isCancellationRequested()) outcome = try { platform.heartbeat() } catch (_: Exception) { ListingOutcome.Unavailable }
            return IoValue.Bool(true)
        }
    }

    private fun maybeLoadConfig() {
        if (loadState == LoadState.LOADED || loadState == LoadState.LOADING || nanoTime() - nextConfigAttempt < 0) return
        loadState = LoadState.LOADING
        val work = ConfigWork(context.dataDirectory.resolve("room-listing.properties"))
        val submission = try { context.io.submit(IoOptions(10_000, 4096), target.sink { result ->
            if (closed) return@sink
            if ((result as? IoResult.Completed)?.value == IoValue.Text("LOADED") && work.configuration != null) {
                val loaded = checkNotNull(work.configuration)
                transport = transportFactory(loaded)
                loadState = LoadState.LOADED
                resetLease()
                sendIfDue()
            } else {
                loadState = LoadState.FAILED; nextConfigAttempt = nanoTime() + 30_000_000_000L
                context.logger.warning("the-extraction listing: configuration unavailable; room-list lease is not reported")
            }
        }, work) } catch (_: Exception) { IoSubmission.Rejected(IoFailure.UNAVAILABLE) }
        if (submission is IoSubmission.Rejected) {
            loadState = LoadState.FAILED; nextConfigAttempt = nanoTime() + 30_000_000_000L
        }
    }

    override fun close() {
        if (closed) return
        closed = true
        timer?.close(); timer = null
        registrations.asReversed().forEach { it.close() }; registrations.clear()
        transport?.close(); transport = null
        ticket?.cancel(); ticket = null
        roomScope = null
    }

    private class ConfigWork(val path: Path) : IoWork {
        @Volatile var configuration: ListingConfiguration? = null
            private set
        override fun run(signal: CancellationSignal): IoValue = try {
            if (signal.isCancellationRequested()) return IoValue.Text("CANCELLED")
            val bytes = Files.newInputStream(path).use { it.readNBytes(16_385) }
            try {
                if (bytes.size > 16_384) return IoValue.Text("TOO_LARGE")
                val text = Charsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT)
                    .onUnmappableCharacter(CodingErrorAction.REPORT).decode(java.nio.ByteBuffer.wrap(bytes)).toString()
                configuration = ListingConfiguration.parse(text)
                IoValue.Text("LOADED")
            } finally { bytes.fill(0) }
        } catch (_: Exception) { IoValue.Text("UNAVAILABLE") }
    }
}
