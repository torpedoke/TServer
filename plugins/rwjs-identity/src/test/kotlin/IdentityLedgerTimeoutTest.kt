package tserver.plugins.extraction.identity

import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import tserver.api.MessageTarget

class IdentityLedgerTimeoutTest {
    @Test fun creatingAttemptExpiresUsingTheOperationClock() {
        val ledger = IdentityLedger()
        val target = MessageTarget("session", "instance", "connection")
        val started = 123_000_000_000L
        val attempt = ledger.beginHello(target, 0, "name", "a".repeat(32), started)!!
        ledger.expire(1_800_000_009L, started + 9_000_000_000L)
        assertSame(attempt, ledger.attempt(target))
        ledger.expire(1_800_000_010L, started + 10_000_000_000L)
        assertNull(ledger.attempt(target))
        assertNotNull(ledger.beginHello(target, 0, "name", "b".repeat(32), started + 10_000_000_000L))
        ledger.created(attempt, "c".repeat(64), "d".repeat(64), 1_800_000_060L)
        assertEquals(IdentityLedger.State.CREATING, ledger.attempt(target)?.state)
    }
    @Test fun timedOutConsumptionQueuesRevocationAndCannotAuthenticateLate() {
        val ledger = IdentityLedger()
        val target = MessageTarget("session", "instance", "connection")
        val attempt = ledger.beginHello(target, 0, "name", "a".repeat(32), -500_000_000_000L)!!
        ledger.created(attempt, "c".repeat(64), "d".repeat(64), 1_800_000_060L)
        assertTrue(ledger.beginConsume(attempt, 1_800_000_001L, -499_000_000_000L))
        assertEquals(listOf(target), ledger.revocableConnections())
        // Wall clock jumps do not shorten or prolong the ten-second operation budget.
        assertTrue(ledger.expire(1_700_000_000L, -490_000_000_000L).isEmpty())
        assertEquals(listOf(target), ledger.expire(1_700_000_000L, -489_000_000_000L))
        ledger.authenticated(attempt, "777", 1_800_000_120L)
        assertNull(ledger.attempt(target))
    }

    @Test fun authenticatedBindingSurvivesConsumeProofExpiryWhileLive() {
        val ledger = IdentityLedger()
        val target = MessageTarget("session", "instance", "connection")
        val attempt = ledger.beginHello(target, 0, "name", "a".repeat(32), 10_000_000_000L)!!
        ledger.created(attempt, "c".repeat(64), "d".repeat(64), 1_800_000_060L)
        assertTrue(ledger.beginConsume(attempt, 1_800_000_001L, 11_000_000_000L))
        ledger.authenticated(attempt, "777", 1_800_000_030L)
        assertTrue(ledger.expire(1_800_000_300L, 311_000_000_000L).isEmpty())
        assertEquals(IdentityLedger.State.AUTHENTICATED, ledger.attempt(target)?.state)
        assertEquals("777", ledger.authenticatedAccounts().single().accountId)
        ledger.retain(emptySet(), 312_000_000_000L)
        assertNull(ledger.attempt(target))
    }
}
