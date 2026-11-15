package tserver.runtime.message

import tserver.api.MessageScope
import tserver.api.RoomPhase
import tserver.game.ChatFrame
import tserver.game.ChatSendFailure
import tserver.game.ChatSendResult
import tserver.game.EnginePhase
import tserver.game.MessageConnectionRef
import tserver.game.MessageAppearance
import tserver.game.MessageRoomSnapshot
import java.nio.charset.StandardCharsets
import java.util.ArrayDeque
import java.util.Collections
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CompletionStage
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/**
 * Session scoped, bounded chat submission queue. submit() is safe from arbitrary producer
 * threads and only validates/queues. A message block is split before reversing its frames for
 * the official client's newest-first display; separate message blocks remain FIFO. drain() and service/sender close are owned by the single
 * session orchestration thread; transport calls and future completion never happen under lock.
 */
class SessionMessages(
    private val transport: MessageTransport,
    private val limits: MessageLimits = MessageLimits(),
    private val nanoTime: () -> Long = System::nanoTime,
) : AutoCloseable {
    private class OwnerToken(val owner: String, val grants: MessageGrants, val lane: MessageLane) {
        var active: Boolean = true
        val acceptedAt = ArrayDeque<Long>()
    }

    private data class Pending(
        val id: Long,
        val token: OwnerToken,
        val frames: List<String>,
        val appearance: MessageAppearance,
        val audience: MessageAudience,
        val lifetime: MessageLifetime,
        val completion: CompletableFuture<MessageDispatchReport>,
    )

    private class TargetProgress(val target: MessageConnectionRef) {
        var submitted = 0
        var nextFrame = 0
        var failure: MessageFailure? = null
    }

    private class Batch(val pending: Pending, val snapshot: MessageRoomSnapshot, targets: List<MessageConnectionRef>) {
        val targets = targets.map(::TargetProgress)
        var targetIndex = 0
    }

    private val lock = Any()
    private val owners = HashMap<String, OwnerToken>()
    private val queue = ArrayDeque<Pending>()
    private val ids = AtomicLong(1L)
    private val draining = AtomicBoolean(false)
    private var closed = false
    private var batch: Batch? = null

    /** Host-owned registration. A duplicate live owner is rejected; callers never supply tokens. */
    fun sender(owner: String, grants: MessageGrants, lane: MessageLane = MessageLane.NORMAL): MessageSender {
        require(owner.isNotBlank()) { "owner must not be blank" }
        val token = synchronized(lock) {
            check(!closed) { "message service is closed" }
            check(!owners.containsKey(owner)) { "owner is already registered" }
            check(owners.size < limits.maxOwners) { "message owner limit reached" }
            OwnerToken(owner, grants, lane).also { owners[owner] = it }
        }
        return Sender(token)
    }

    private inner class Sender(private val token: OwnerToken) : MessageSender {
        private val senderClosed = AtomicBoolean(false)

        override fun submit(request: MessageRequest): MessageSubmission {
            val appearance = request.appearance
            if (appearance is MessageAppearance.ServerLabel && !tserver.game.validMessageLabel(appearance.label)) {
                return MessageSubmission.Rejected(MessageFailure.INVALID_CONTENT)
            }
            val planned = planFrames(request.text)
                ?: return MessageSubmission.Rejected(MessageFailure.INVALID_CONTENT)
            val frames = if (request.newestFirstDisplay) planned.asReversed().toList() else planned
            // Sample the injected clock outside the lock; only the immutable timestamp is used
            // while atomically checking rate/queue limits and accepting the request.
            val sampledNow = nanoTime()
            val future = CompletableFuture<MessageDispatchReport>()
            val pending: Pending
            synchronized(lock) {
                if (closed) return MessageSubmission.Rejected(MessageFailure.SERVICE_CLOSED)
                if (senderClosed.get() || !token.active || owners[token.owner] !== token) {
                    return MessageSubmission.Rejected(MessageFailure.OWNER_CLOSED)
                }
                if (!authorized(token, request.audience)) return MessageSubmission.Rejected(MessageFailure.DENIED)
                // 阶段作用域在入队时就做结构性检查，避免无效请求占用配额；活引擎快照只在
                // 编排线程的 prepare/drain 中采样，submit 不会读取游戏状态。
                lifetimeProblem(request)?.let { return MessageSubmission.Rejected(it) }
                // Count stale requests from a prior registration too; closing/re-registering
                // cannot be used to bypass the configured per-owner queue quota.
                val ownerPending = queue.count { it.token.owner == token.owner }
                if (ownerPending >= limits.pendingPerOwner) {
                    return MessageSubmission.Rejected(MessageFailure.QUEUE_FULL)
                }
                if (queue.size >= limits.capacity ||
                    (token.lane == MessageLane.NORMAL && queue.size >= limits.capacity - limits.reservedCoreCapacity)
                ) return MessageSubmission.Rejected(MessageFailure.QUEUE_FULL)

                val previous = token.acceptedAt.peekLast()
                val now = if (previous == null || sampledNow >= previous) sampledNow else previous
                while (token.acceptedAt.isNotEmpty() && elapsedAtLeastOneSecond(now, token.acceptedAt.first)) {
                    token.acceptedAt.removeFirst()
                }
                if (token.acceptedAt.size >= limits.requestsPerSecond) {
                    return MessageSubmission.Rejected(MessageFailure.RATE_LIMITED)
                }
                val id = ids.getAndIncrement()
                pending = Pending(id, token, frames, request.appearance, request.audience, request.lifetime, future)
                queue.addLast(pending)
                token.acceptedAt.addLast(now)
            }
            return MessageSubmission.Accepted(pending.id, future.minimalCompletionStage())
        }

        /** Revokes only this exact registration; a later registration cannot revive its requests. */
        override fun close() {
            synchronized(lock) {
                if (!senderClosed.compareAndSet(false, true)) return
                token.active = false
                if (owners[token.owner] === token) owners.remove(token.owner)
            }
        }
    }

    private fun authorized(token: OwnerToken, audience: MessageAudience): Boolean = when (audience) {
        MessageAudience.Broadcast -> token.grants.broadcast
        is MessageAudience.Direct -> token.grants.direct
    }

    /** 纯数据校验；真正的会话、实例、代次和阶段比对在每次快照/帧发送前完成。 */
    private fun lifetimeProblem(request: MessageRequest): MessageFailure? {
        val scope = (request.lifetime as? MessageLifetime.Stage)?.scope ?: return null
        if (scope.sessionId.isBlank() || scope.instanceId.isBlank() || scope.generation < 0) {
            return MessageFailure.STALE_MATCH
        }
        val target = (request.audience as? MessageAudience.Direct)?.target
        if (target != null &&
            (target.sessionId.value != scope.sessionId || target.instanceId != scope.instanceId)
        ) {
            return MessageFailure.STALE_TARGET
        }
        return null
    }

    /** Performs all text validation and segmentation before the request becomes visible. */
    private fun planFrames(text: String): List<String>? {
        if (text.isEmpty() || text.length > limits.maxTextLength) return null
        var index = 0
        while (index < text.length) {
            val ch = text[index]
            when {
                ch.isHighSurrogate() -> {
                    if (index + 1 >= text.length || !text[index + 1].isLowSurrogate()) return null
                    index += 2
                }
                ch.isLowSurrogate() -> return null
                Character.isISOControl(ch) && ch != '\n' && ch != '\r' && ch != '\t' -> return null
                else -> index++
            }
        }

        // Validate encoding up front. The length check above bounds this allocation; segmentation
        // below only cuts between code points, so every emitted frame is valid UTF-8 as well.
        val utf8 = text.toByteArray(StandardCharsets.UTF_8)
        if (utf8.isEmpty()) return null
        val frames = ArrayList<String>()
        val lines = ArrayList<String>()
        val line = StringBuilder()
        var cursor = 0
        while (cursor < text.length) {
            when (val ch = text[cursor]) {
                '\r' -> {
                    if (cursor + 1 < text.length && text[cursor + 1] == '\n') cursor++
                    lines += line.toString()
                    line.setLength(0)
                }
                '\n' -> {
                    lines += line.toString()
                    line.setLength(0)
                }
                '\t' -> line.append(' ')
                else -> line.append(ch)
            }
            cursor++
        }
        lines += line.toString()

        for (rawLine in lines) {
            val content = rawLine.trim()
            if (content.isEmpty()) continue
            var start = 0
            while (start < content.length) {
                var end = start
                var units = 0
                while (end < content.length) {
                    val codePoint = content.codePointAt(end)
                    val width = Character.charCount(codePoint)
                    if (units + width > limits.maxFrameLength) break
                    units += width
                    end += width
                }
                if (end == start) return null
                frames += content.substring(start, end)
                if (frames.size > limits.maxFramesPerMessage) return null
                start = end
            }
        }
        if (frames.isEmpty()) return null
        return Collections.unmodifiableList(frames)
    }

    /** Drains at most [maxFrames] actual transport send attempts, keeping an unfinished message at FIFO head. */
    fun drain(maxFrames: Int = 24): Int {
        require(maxFrames > 0)
        synchronized(lock) {
            if (closed) return 0
            check(draining.compareAndSet(false, true)) { "message drain cannot run concurrently or recursively" }
        }
        var attempts = 0
        var work = 0L
        // 与队列容量解耦，增大容量也不能使一次 drain 做无限多的无效工作。
        val workBudget = maxFrames.toLong() * 3 + 1
        var sampledBatch: Batch? = null
        var frameRoom: RoomCheck? = null
        try {
            while (true) {
                if (work >= workBudget) return attempts
                if (batch == null && attempts >= maxFrames) return attempts
                work++
                var current = batch
                if (current == null) {
                    val pending = synchronized(lock) { queue.peekFirst() } ?: return attempts
                    val prepared = prepareBatch(pending)
                    if (prepared is Prepared.Done) {
                        finishHead(pending, prepared.report)
                        continue
                    }
                    current = (prepared as Prepared.Ready).batch
                    batch = current
                    sampledBatch = current
                    frameRoom = RoomCheck(current.snapshot)
                    if (current.targets.isEmpty()) {
                        finishHead(pending, report(pending, MessageDispatchStatus.EMPTY, emptyList()))
                        batch = null
                        continue
                    }
                }

                if (!ownerIsActive(current.pending.token)) {
                    current.targets.drop(current.targetIndex).forEach { target ->
                        if (target.submitted < current.pending.frames.size && target.failure == null) {
                            target.failure = MessageFailure.OWNER_CLOSED
                        }
                    }
                    current.targetIndex = current.targets.size
                    finishHead(current.pending, completedReport(current))
                    batch = null
                    continue
                }

                val progress = current.targets[current.targetIndex]
                if (progress.failure != null || progress.nextFrame >= current.pending.frames.size) {
                    current.targetIndex++
                    if (current.targetIndex >= current.targets.size) {
                        finishHead(current.pending, completedReport(current))
                        batch = null
                    }
                    continue
                }

                if (attempts >= maxFrames) return attempts
                if (sampledBatch !== current) {
                    sampledBatch = current
                    frameRoom = readRoom()
                }
                when (val validity = validateForFrame(current, progress.target, requireNotNull(frameRoom))) {
                    is FrameValidity.Invalid -> progress.failure = validity.failure
                    FrameValidity.Valid -> {
                        val frame = ChatFrame(current.pending.frames[progress.nextFrame], current.pending.appearance)
                        val sent = try {
                            transport.send(progress.target, frame)
                        } catch (_: Exception) {
                            ChatSendResult.Rejected(ChatSendFailure.ENGINE_FAILURE)
                        }
                        attempts++
                        when (sent) {
                            ChatSendResult.Submitted -> {
                                progress.submitted++
                                progress.nextFrame++
                            }
                            is ChatSendResult.Rejected -> progress.failure = sent.reason.toMessageFailure()
                        }
                    }
                }
            }
        } finally {
            draining.set(false)
        }
    }

    private sealed interface Prepared {
        data class Ready(val batch: Batch) : Prepared
        data class Done(val report: MessageDispatchReport) : Prepared
    }

    private fun prepareBatch(pending: Pending): Prepared {
        val ownerActive = synchronized(lock) { !closed && pending.token.active && owners[pending.token.owner] === pending.token }
        if (!ownerActive) return Prepared.Done(rejectedReport(pending, MessageFailure.OWNER_CLOSED))
        val snapshot = try {
            transport.snapshot()
        } catch (_: Exception) {
            return Prepared.Done(rejectedReport(pending, MessageFailure.SEND_FAILED))
        } ?: return Prepared.Done(rejectedReport(pending, MessageFailure.NOT_READY))
        if (snapshot.phase != EnginePhase.LOBBY && snapshot.phase != EnginePhase.IN_MATCH) {
            return Prepared.Done(rejectedReport(pending, MessageFailure.NOT_READY))
        }
        val lifetime = pending.lifetime
        if (lifetime is MessageLifetime.Match && lifetime.generation != snapshot.generation) {
            return Prepared.Done(rejectedReport(pending, MessageFailure.STALE_MATCH))
        }
        if (lifetime is MessageLifetime.Stage && !stageMatches(snapshot, lifetime.scope)) {
            return Prepared.Done(rejectedReport(pending, MessageFailure.STALE_MATCH))
        }
        val frozen = when (val audience = pending.audience) {
            MessageAudience.Broadcast -> snapshot.recipients.toList().distinct()
            is MessageAudience.Direct -> {
                val target = audience.target
                if (!sameSessionInstance(snapshot, target) || target !in snapshot.recipients ||
                    (lifetime is MessageLifetime.Stage &&
                        (target.sessionId.value != lifetime.scope.sessionId ||
                            target.instanceId != lifetime.scope.instanceId))
                ) {
                    return Prepared.Done(report(pending, MessageDispatchStatus.REJECTED,
                        listOf(MessageTargetResult(target, 0, pending.frames.size, MessageFailure.STALE_TARGET)),
                        MessageFailure.STALE_TARGET))
                }
                listOf(target)
            }
        }
        if (frozen.size > limits.maxTargets) {
            return Prepared.Done(rejectedReport(pending, MessageFailure.TOO_MANY_TARGETS))
        }
        return Prepared.Ready(Batch(pending, snapshot, frozen))
    }

    private sealed interface FrameValidity {
        data object Valid : FrameValidity
        data class Invalid(val failure: MessageFailure) : FrameValidity
    }

    private data class RoomCheck(val snapshot: MessageRoomSnapshot?, val failure: MessageFailure? = null)

    private fun readRoom(): RoomCheck = try {
        val snapshot = transport.snapshot()
        RoomCheck(snapshot, if (snapshot == null) MessageFailure.NOT_READY else null)
    } catch (_: Exception) { RoomCheck(null, MessageFailure.SEND_FAILED) }

    /** 同一批次每轮复用采样；编排线程内不会自行改变代次，真实连接在发送任务中再检查。 */
    private fun validateForFrame(batch: Batch, target: MessageConnectionRef, room: RoomCheck): FrameValidity {
        val pending = batch.pending
        room.failure?.let { return FrameValidity.Invalid(it) }
        val snapshot = room.snapshot ?: return FrameValidity.Invalid(MessageFailure.NOT_READY)
        if (snapshot.phase != EnginePhase.LOBBY && snapshot.phase != EnginePhase.IN_MATCH) {
            return FrameValidity.Invalid(MessageFailure.NOT_READY)
        }
        if (snapshot.sessionId != batch.snapshot.sessionId || snapshot.instanceId != batch.snapshot.instanceId ||
            !sameSessionInstance(snapshot, target) || target !in snapshot.recipients
        ) return FrameValidity.Invalid(MessageFailure.STALE_TARGET)
        val lifetime = pending.lifetime
        if (lifetime is MessageLifetime.Match && snapshot.generation != lifetime.generation) {
            return FrameValidity.Invalid(MessageFailure.STALE_MATCH)
        }
        if (lifetime is MessageLifetime.Stage && !stageMatches(snapshot, lifetime.scope)) {
            return FrameValidity.Invalid(MessageFailure.STALE_MATCH)
        }
        return FrameValidity.Valid
    }

    private fun sameSessionInstance(snapshot: MessageRoomSnapshot, target: MessageConnectionRef): Boolean =
        target.sessionId == snapshot.sessionId && target.instanceId == snapshot.instanceId

    /** 会话、实例、代次和阶段必须同时匹配；阶段回到 LOBBY 或代次推进后旧作用域永久失效。 */
    private fun stageMatches(snapshot: MessageRoomSnapshot, scope: MessageScope): Boolean =
        scope.sessionId == snapshot.sessionId.value &&
            scope.instanceId == snapshot.instanceId &&
            scope.generation == snapshot.generation.value &&
            when (scope.phase) {
                RoomPhase.LOBBY -> snapshot.phase == EnginePhase.LOBBY
                RoomPhase.IN_MATCH -> snapshot.phase == EnginePhase.IN_MATCH
            }

    private fun ownerIsActive(token: OwnerToken): Boolean = synchronized(lock) {
        !closed && token.active && owners[token.owner] === token
    }

    private fun completedReport(batch: Batch): MessageDispatchReport {
        val results = batch.targets.map { progress ->
            MessageTargetResult(progress.target, progress.submitted, batch.pending.frames.size, progress.failure)
        }
        val anySubmitted = results.any { it.submittedFrames > 0 }
        val anyFailed = results.any { it.failure != null || it.submittedFrames < it.totalFrames }
        val status = when {
            !anySubmitted -> MessageDispatchStatus.REJECTED
            anyFailed -> MessageDispatchStatus.PARTIAL
            else -> MessageDispatchStatus.SUBMITTED
        }
        val failure = results.firstNotNullOfOrNull { it.failure }
        return report(batch.pending, status, results, failure)
    }

    private fun rejectedReport(pending: Pending, failure: MessageFailure) =
        report(pending, MessageDispatchStatus.REJECTED, emptyList(), failure)

    private fun report(
        pending: Pending,
        status: MessageDispatchStatus,
        targets: List<MessageTargetResult>,
        failure: MessageFailure? = null,
    ) = MessageDispatchReport(pending.id, status, Collections.unmodifiableList(targets.toList()), failure)

    /** Removes head under lock, then completes outside it so dependent callbacks cannot re-enter locked state. */
    private fun finishHead(pending: Pending, result: MessageDispatchReport) {
        synchronized(lock) {
            if (queue.peekFirst() === pending) queue.removeFirst()
        }
        pending.completion.complete(result)
    }

    private fun elapsedAtLeastOneSecond(now: Long, then: Long): Boolean = now - then >= 1_000_000_000L

    override fun close() {
        val (activeBatch, abandoned) = synchronized(lock) {
            check(!draining.get()) { "message service close must be serialized with drain" }
            if (closed) return
            closed = true
            owners.values.forEach { it.active = false }
            owners.clear()
            val active = batch
            batch = null
            val pending = queue.toList()
            queue.clear()
            active to pending
        }
        // Do not invoke CompletionStage dependents while holding the queue lock.
        if (activeBatch != null) {
            activeBatch.targets.forEach { target ->
                if (target.submitted < activeBatch.pending.frames.size && target.failure == null) {
                    target.failure = MessageFailure.SERVICE_CLOSED
                }
            }
            activeBatch.pending.completion.complete(completedReport(activeBatch))
        }
        abandoned.filterNot { activeBatch != null && it === activeBatch.pending }.forEach {
            it.completion.complete(rejectedReport(it, MessageFailure.SERVICE_CLOSED))
        }
    }

    private fun ChatSendFailure.toMessageFailure(): MessageFailure = when (this) {
        ChatSendFailure.NOT_READY -> MessageFailure.NOT_READY
        ChatSendFailure.STALE_TARGET -> MessageFailure.STALE_TARGET
        ChatSendFailure.INVALID_CONTENT -> MessageFailure.INVALID_CONTENT
        ChatSendFailure.UNSUPPORTED -> MessageFailure.UNSUPPORTED
        ChatSendFailure.ENGINE_FAILURE -> MessageFailure.SEND_FAILED
    }
}
