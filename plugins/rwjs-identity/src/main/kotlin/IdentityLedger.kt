package tserver.plugins.extraction.identity

import tserver.api.MessageTarget

/** Host-thread only. Attempt object identity and epoch invalidate every late callback. */
internal class IdentityLedger {
    internal data class Attempt(
        val target: MessageTarget,
        val slot: Int,
        val name: String,
        val nonce: String,
        val epoch: Long,
        var lastHelloNanos: Long,
        var operationStartedAt: Long,
        var state: State = State.CREATING,
        var challenge: String? = null,
        var observer: String? = null,
        var challengeExpiresAt: Long = 0,
        var accountId: String? = null,
        var accountExpiresAt: Long = 0,
    )
    enum class State { IDLE, CREATING, CHALLENGED, CONSUMING, AUTHENTICATED }
    private val attempts = linkedMapOf<MessageTarget, Attempt>()
    private var epoch = 0L

    fun beginHello(target: MessageTarget, slot: Int, name: String, nonce: String, nowNanos: Long): Attempt? {
        val previous = attempts[target]
        if (previous != null && (previous.state == State.CREATING || previous.state == State.CONSUMING ||
                nowNanos - previous.lastHelloNanos < 5_000_000_000L)) return null
        if (previous == null && attempts.size >= 128) return null
        val attempt = Attempt(target, slot, name, nonce, ++epoch, nowNanos, nowNanos)
        attempts[target] = attempt
        return attempt
    }
    fun attempt(target: MessageTarget): Attempt? = attempts[target]
    fun created(attempt: Attempt, challenge: String, observer: String, expiresAt: Long) {
        if (current(attempt) && attempt.state == State.CREATING) {
            attempt.challenge = challenge; attempt.observer = observer; attempt.challengeExpiresAt = expiresAt; attempt.state = State.CHALLENGED
        }
    }
    fun beginConsume(attempt: Attempt, now: Long, nowNanos: Long): Boolean {
        if (!current(attempt) || attempt.state != State.CHALLENGED || attempt.challengeExpiresAt <= now) return false
        attempt.state = State.CONSUMING
        attempt.operationStartedAt = nowNanos
        return true
    }
    fun authenticated(attempt: Attempt, accountId: String, expiresAt: Long) {
        if (current(attempt) && attempt.state == State.CONSUMING) {
            attempt.accountId = accountId; attempt.accountExpiresAt = expiresAt
            attempt.challenge = null; attempt.observer = null; attempt.state = State.AUTHENTICATED
        }
    }
    fun rejected(attempt: Attempt) {
        if (current(attempt) && attempt.state in setOf(State.CREATING, State.CONSUMING, State.CHALLENGED)) {
            attempt.challenge = null; attempt.observer = null; attempt.state = State.IDLE
        }
    }
    fun remove(target: MessageTarget): Attempt? = attempts.remove(target)
    fun retain(targets: Set<MessageTarget>, nowNanos: Long) {
        attempts.keys.retainAll(targets)
        for ((target, attempt) in attempts.toMap()) if (attempt.state == State.IDLE &&
            nowNanos - attempt.lastHelloNanos >= 5_000_000_000L) remove(target)
    }
    /**
     * Expired consume calls may have reached the platform; their connections must be revoked.
     * Authenticated bindings remain valid for the lifetime of the live host connection until
     * disconnect, room change, explicit clear, or replacement hello.
     */
    fun expire(now: Long, nowNanos: Long): List<MessageTarget> {
        val revoke = mutableListOf<MessageTarget>()
        for ((target, attempt) in attempts.toMap()) {
            if ((attempt.state == State.CHALLENGED && attempt.challengeExpiresAt <= now) ||
                (attempt.state in setOf(State.CREATING, State.CONSUMING) &&
                    nowNanos - attempt.operationStartedAt >= 10_000_000_000L)) {
                if (attempt.state == State.CONSUMING) revoke += target
                remove(target)
            }
        }
        return revoke
    }
    fun revocableConnections(): List<MessageTarget> = attempts.values.filter {
        it.state == State.CONSUMING || it.accountId != null
    }.map { it.target }
    fun authenticatedAccounts(): List<AuthenticatedIdentity> = attempts.values.mapNotNull { attempt ->
        attempt.accountId?.takeIf { attempt.state == State.AUTHENTICATED }?.let { account ->
            AuthenticatedIdentity(attempt.target, attempt.target.playerId, attempt.slot, attempt.name, account, attempt.accountExpiresAt)
        }
    }
    private fun current(attempt: Attempt): Boolean = attempts[attempt.target] === attempt
}

internal data class AuthenticatedIdentity(
    val target: MessageTarget,
    val connectionId: String,
    val slot: Int,
    val name: String,
    val accountId: String,
    val expiresAt: Long,
)
