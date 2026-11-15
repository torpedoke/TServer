package tserver.runtime.room.entry

import java.time.Duration
import java.util.concurrent.atomic.AtomicReference
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import tserver.api.AuthenticatedAccount
import tserver.room.*

class EntryAuthenticationSessionsTest {
    private class Fixture(maxSessions: Int = 128) : AutoCloseable {
        val room = RoomRef(ServerRef(ClusterId("cluster"), ServerId("server")), RoomInstanceId("entry"))
        val connection = ConnectionRef(room, ConnectionId("connection"))
        val identity = ConnectionIdentity("client-name", "client-fingerprint")
        val assertion = AuthenticatedAccount("opaque-account", "external-provider", "unrelated-subject")
        var now = 0L
        var live: List<ConnectionRef>? = listOf(connection)
        val metadata = mutableMapOf(connection to identity)
        var connectionRead: () -> Unit = {}
        var identityRead: () -> Unit = {}
        val sessions = EntryAuthenticationSessions(room, {
            connectionRead()
            live
        }, {
            identityRead()
            metadata[it]
        }, Duration.ofSeconds(10), maxSessions) { now }

        fun authenticate(connection: ConnectionRef = this.connection, account: AuthenticatedAccount = assertion) =
            sessions.authenticate(connection, account)

        override fun close() = sessions.close()
    }

    private fun rejected(failure: RoomFailure, result: RoomResult<Unit>) {
        assertEquals(RoomResult.Rejected(failure), result)
    }

    @Test fun identityFieldBoundsMatchTheWorkerTransportContract() {
        val maximum = AuthenticatedAccount("a".repeat(128), "p".repeat(128), "s".repeat(256))
        Fixture().use { f ->
            assertEquals(RoomResult.Value(Unit), f.authenticate(account = maximum))
            assertEquals(maximum, f.sessions.account(f.connection))
        }
        for (oversized in listOf(maximum.copy(accountId = "a".repeat(129)),
            maximum.copy(provider = "p".repeat(129)), maximum.copy(subject = "s".repeat(257)))) {
            Fixture().use { f ->
                rejected(RoomFailure.INVALID_ARGUMENT, f.authenticate(account = oversized))
                assertNull(f.sessions.account(f.connection))
                assertEquals(RoomResult.Value(Unit), f.authenticate(account = maximum),
                    "Invalid fields must not consume or poison the connection session")
            }
        }
    }

    @Test fun arbitraryProviderAndSubjectAreBoundToTheExactLiveConnection() {
        Fixture().use { f ->
            assertEquals(RoomResult.Value(Unit), f.authenticate())
            assertEquals(f.assertion, f.sessions.account(f.connection))
            val other = ConnectionRef(f.room, ConnectionId("other"))
            f.live = listOf(f.connection, other)
            f.metadata[other] = f.identity
            assertNull(f.sessions.account(other), "Same name and fingerprint are not authentication")
            assertEquals(RoomResult.Value(Unit), f.authenticate(other,
                AuthenticatedAccount("another-account", "another-provider", "another-subject")))
            assertEquals("another-provider", f.sessions.account(other)?.provider)
            assertEquals(f.assertion, f.sessions.account(f.connection))
        }
    }

    @Test fun subjectProviderAndAccountChangesRequireExplicitForget() {
        Fixture().use { f ->
            assertEquals(RoomResult.Value(Unit), f.authenticate())
            for (changed in listOf(f.assertion.copy(provider = "different"),
                f.assertion.copy(subject = "different"), f.assertion.copy(accountId = "different"))) {
                rejected(RoomFailure.KEY_CONFLICT, f.authenticate(account = changed))
                assertEquals(f.assertion, f.sessions.account(f.connection))
            }
            f.sessions.forget(f.connection)
            assertNull(f.sessions.account(f.connection))
            val replacement = f.assertion.copy(provider = "different", subject = "new-subject")
            assertEquals(RoomResult.Value(Unit), f.authenticate(account = replacement))
            assertEquals(replacement, f.sessions.account(f.connection))
        }
    }

    @Test fun repeatedAssertionsAndForgetCannotRenewTheInitialLifetime() {
        Fixture().use { f ->
            assertEquals(RoomResult.Value(Unit), f.authenticate())
            f.now = Duration.ofSeconds(9).toNanos()
            assertEquals(RoomResult.Value(Unit), f.authenticate())
            f.sessions.forget(f.connection)
            assertEquals(RoomResult.Value(Unit), f.authenticate(account = f.assertion.copy(subject = "new")))
            f.now = Duration.ofSeconds(10).toNanos()
            assertNull(f.sessions.account(f.connection))
            rejected(RoomFailure.EXPIRED, f.authenticate())
            rejected(RoomFailure.EXPIRED, f.authenticate())
            f.sessions.forget(f.connection)
            rejected(RoomFailure.EXPIRED, f.authenticate())
        }
    }

    @Test fun expiryIsDetectedByAuthenticateAndPruneEvenWithoutAccountReads() {
        for (prune in listOf(false, true)) Fixture().use { f ->
            assertEquals(RoomResult.Value(Unit), f.authenticate())
            f.now = Duration.ofSeconds(10).toNanos()
            if (prune) f.sessions.prune()
            rejected(RoomFailure.EXPIRED, f.authenticate())
            assertNull(f.sessions.account(f.connection))
        }
    }

    @Test fun missingDuplicateAndForeignConnectionsAreRejected() {
        Fixture().use { f ->
            val foreign = f.connection.copy(room = f.room.copy(instance = RoomInstanceId("old-entry")))
            rejected(RoomFailure.STALE_ROOM, f.authenticate(foreign))
            assertNull(f.sessions.account(foreign))
            f.live = emptyList()
            rejected(RoomFailure.STALE_CONNECTION, f.authenticate())
            f.live = listOf(f.connection, f.connection)
            rejected(RoomFailure.STALE_CONNECTION, f.authenticate())
            f.live = listOf(f.connection)
            f.metadata.clear()
            rejected(RoomFailure.STALE_CONNECTION, f.authenticate())
        }
    }

    @Test fun observedDisconnectRevokesOldRefAndDoesNotTransferToSameNameReconnect() {
        for (prune in listOf(false, true)) Fixture().use { f ->
            assertEquals(RoomResult.Value(Unit), f.authenticate())
            val reconnected = ConnectionRef(f.room, ConnectionId("reconnected"))
            f.live = listOf(reconnected)
            f.metadata[reconnected] = f.identity
            if (prune) f.sessions.prune() else assertNull(f.sessions.account(f.connection))
            assertNull(f.sessions.account(reconnected))
            rejected(RoomFailure.STALE_CONNECTION, f.authenticate())
            // The host never republishes or reuses a disconnected ref in a later live snapshot.
            f.sessions.forget(f.connection)
            rejected(RoomFailure.STALE_CONNECTION, f.authenticate())
            assertEquals(RoomResult.Value(Unit), f.authenticate(reconnected))
        }
    }

    @Test fun metadataChangesAndMissingIdentityPermanentlyRevokeTheBinding() {
        for (changed in listOf(ConnectionIdentity("changed-name", "client-fingerprint"),
            ConnectionIdentity("client-name", "changed-fingerprint"), null)) {
            for (prune in listOf(false, true)) Fixture().use { f ->
                assertEquals(RoomResult.Value(Unit), f.authenticate())
                if (changed == null) f.metadata.clear() else f.metadata[f.connection] = changed
                if (prune) f.sessions.prune() else assertNull(f.sessions.account(f.connection))
                rejected(RoomFailure.STALE_CONNECTION, f.authenticate())
                f.metadata[f.connection] = f.identity
                assertNull(f.sessions.account(f.connection))
                rejected(RoomFailure.STALE_CONNECTION, f.authenticate())
            }
        }
    }

    @Test fun repeatedAuthenticateAlsoRechecksMetadataAndLiveFacts() {
        Fixture().use { f ->
            assertEquals(RoomResult.Value(Unit), f.authenticate())
            f.metadata[f.connection] = f.identity.copy(clientFingerprint = "changed")
            rejected(RoomFailure.STALE_CONNECTION, f.authenticate())
            f.metadata[f.connection] = f.identity
            rejected(RoomFailure.STALE_CONNECTION, f.authenticate())
        }
        Fixture().use { f ->
            assertEquals(RoomResult.Value(Unit), f.authenticate())
            f.live = listOf(f.connection, f.connection)
            rejected(RoomFailure.STALE_CONNECTION, f.authenticate())
            f.live = listOf(f.connection)
            assertNull(f.sessions.account(f.connection))
        }
    }

    @Test fun nullConnectionsFailClosedWithoutFabricatingADisconnect() {
        Fixture().use { f ->
            f.live = null
            rejected(RoomFailure.NOT_READY, f.authenticate())
            f.live = listOf(f.connection)
            assertEquals(RoomResult.Value(Unit), f.authenticate())
            f.live = null
            assertNull(f.sessions.account(f.connection))
            rejected(RoomFailure.NOT_READY, f.authenticate())
            f.sessions.prune()
            f.live = listOf(f.connection)
            assertEquals(f.assertion, f.sessions.account(f.connection))
            f.now = Duration.ofSeconds(10).toNanos()
            f.live = null
            f.sessions.prune()
            f.live = listOf(f.connection)
            rejected(RoomFailure.EXPIRED, f.authenticate())
        }
    }

    @Test fun invalidAssertionFieldsReturnTypedFailuresWithoutConsumingCapacity() {
        Fixture(maxSessions = 1).use { f ->
            for (invalid in listOf("", " ", "x".repeat(257), "a\u0000b", "a\nb", "a\u007fb")) {
                for (account in listOf(f.assertion.copy(accountId = invalid),
                    f.assertion.copy(provider = invalid), f.assertion.copy(subject = invalid))) {
                    rejected(RoomFailure.INVALID_ARGUMENT, f.authenticate(account = account))
                }
            }
            val boundary = AuthenticatedAccount("a".repeat(128), "p".repeat(128), "s".repeat(256))
            assertEquals(RoomResult.Value(Unit), f.authenticate(account = boundary))
            assertEquals(boundary, f.sessions.account(f.connection))
        }
    }

    @Test fun capacityRetainsStillLiveTerminalRecordsRatherThanEvictingReplayProtection() {
        Fixture(maxSessions = 1).use { f ->
            assertEquals(RoomResult.Value(Unit), f.authenticate())
            val other = ConnectionRef(f.room, ConnectionId("other"))
            f.live = listOf(f.connection, other)
            f.metadata[other] = f.identity
            rejected(RoomFailure.LIMIT_REACHED, f.authenticate(other))
            assertEquals(f.assertion, f.sessions.account(f.connection))
            f.now = Duration.ofSeconds(10).toNanos()
            f.sessions.prune()
            f.sessions.forget(f.connection)
            rejected(RoomFailure.LIMIT_REACHED, f.authenticate(other))
            rejected(RoomFailure.EXPIRED, f.authenticate())
        }
    }

    @Test fun sequentialDisconnectedConnectionsDoNotExhaustCapacityWithOrWithoutHostPrune() {
        for (prune in listOf(false, true)) Fixture(maxSessions = 1).use { f ->
            repeat(140) { index ->
                val connection = ConnectionRef(f.room, ConnectionId("connection-$index"))
                f.live = listOf(connection)
                f.metadata.clear()
                f.metadata[connection] = f.identity
                assertEquals(RoomResult.Value(Unit), f.authenticate(connection))
                assertEquals(f.assertion, f.sessions.account(connection))
                f.sessions.forget(connection)
                assertNull(f.sessions.account(connection))
                f.live = emptyList()
                if (prune) f.sessions.prune()
                assertNull(f.sessions.account(connection))
            }
        }
    }

    @Test fun pruneDropsDisconnectedTerminalRecordsButNullSnapshotCannotReleaseCapacity() {
        Fixture(maxSessions = 1).use { f ->
            assertEquals(RoomResult.Value(Unit), f.authenticate())
            f.now = Duration.ofSeconds(10).toNanos()
            f.sessions.forget(f.connection)
            f.live = null
            f.sessions.prune()
            f.live = listOf(f.connection)
            rejected(RoomFailure.EXPIRED, f.authenticate())
            val other = ConnectionRef(f.room, ConnectionId("other"))
            f.metadata[other] = f.identity
            f.live = listOf(f.connection, other)
            rejected(RoomFailure.LIMIT_REACHED, f.authenticate(other))
            f.live = listOf(other)
            f.sessions.prune()
            assertNull(f.sessions.account(f.connection))
            assertEquals(RoomResult.Value(Unit), f.authenticate(other))
        }
    }

    @Test fun liveForgottenAndExpiredRefCannotRenewThroughRepeatedPruneOrCapacityPressure() {
        Fixture(maxSessions = 1).use { f ->
            assertEquals(RoomResult.Value(Unit), f.authenticate())
            f.sessions.forget(f.connection)
            val other = ConnectionRef(f.room, ConnectionId("other"))
            f.metadata[other] = f.identity
            f.live = listOf(f.connection, other)
            f.sessions.prune()
            rejected(RoomFailure.LIMIT_REACHED, f.authenticate(other))
            f.now = Duration.ofSeconds(10).toNanos()
            repeat(5) {
                f.sessions.prune()
                f.sessions.forget(f.connection)
                rejected(RoomFailure.EXPIRED, f.authenticate())
                rejected(RoomFailure.LIMIT_REACHED, f.authenticate(other))
                assertNull(f.sessions.account(f.connection))
            }
        }
    }

    @Test fun foreignThreadCannotReadBindForgetPruneOrClose() {
        Fixture().use { f ->
            assertEquals(RoomResult.Value(Unit), f.authenticate())
            val failure = AtomicReference<Throwable?>()
            val thread = Thread {
                try {
                    rejected(RoomFailure.NOT_AUTHORIZED, f.authenticate())
                    assertNull(f.sessions.account(f.connection))
                    assertThrows(IllegalStateException::class.java) { f.sessions.forget(f.connection) }
                    assertThrows(IllegalStateException::class.java) { f.sessions.prune() }
                    assertThrows(IllegalStateException::class.java) { f.sessions.close() }
                } catch (error: Throwable) {
                    failure.set(error)
                }
            }
            thread.start()
            thread.join()
            failure.get()?.let { throw it }
            assertEquals(f.assertion, f.sessions.account(f.connection))
        }
    }

    @Test fun closeDuringFactReadPreventsInFlightBindingAndAllFutureUse() {
        for (duringIdentity in listOf(false, true)) Fixture().use { f ->
            val close = { f.sessions.close() }
            if (duringIdentity) f.identityRead = close else f.connectionRead = close
            rejected(RoomFailure.STALE_ROOM, f.authenticate())
            f.connectionRead = {}
            f.identityRead = {}
            assertNull(f.sessions.account(f.connection))
            rejected(RoomFailure.STALE_ROOM, f.authenticate())
            f.sessions.forget(f.connection)
            f.sessions.prune()
            f.sessions.close()
            rejected(RoomFailure.STALE_ROOM, f.authenticate())
        }
    }

    @Test fun closeDuringAccountAndPruneCannotReturnOrRestoreAnAssertion() {
        for (prune in listOf(false, true)) Fixture().use { f ->
            assertEquals(RoomResult.Value(Unit), f.authenticate())
            f.identityRead = { f.sessions.close() }
            if (prune) f.sessions.prune() else assertNull(f.sessions.account(f.connection))
            f.identityRead = {}
            assertNull(f.sessions.account(f.connection))
            rejected(RoomFailure.STALE_ROOM, f.authenticate())
        }
    }

    @Test fun reentrantForgetCancelsAnAssertionEvenBeforeItsFirstInsertion() {
        Fixture().use { f ->
            f.identityRead = { f.sessions.forget(f.connection) }
            rejected(RoomFailure.INVALID_STATE, f.authenticate())
            f.identityRead = {}
            assertNull(f.sessions.account(f.connection))
            assertEquals(RoomResult.Value(Unit), f.authenticate())
            f.identityRead = { f.sessions.forget(f.connection) }
            assertNull(f.sessions.account(f.connection))
            f.identityRead = {}
            assertNull(f.sessions.account(f.connection))
        }
    }

    @Test fun reentrantReadsAndAssertionsCannotRecursivelyInvokeSuppliers() {
        Fixture().use { f ->
            var calls = 0
            f.identityRead = {
                calls++
                rejected(RoomFailure.INVALID_STATE, f.authenticate())
                assertNull(f.sessions.account(f.connection))
                f.sessions.prune()
            }
            assertEquals(RoomResult.Value(Unit), f.authenticate())
            assertEquals(1, calls)
            assertEquals(f.assertion, f.sessions.account(f.connection))
            assertEquals(2, calls)
        }
    }

    @Test fun supplierExceptionsFailClosedWithoutRevokingUnknownFactsOrLeakingDetails() {
        Fixture().use { f ->
            f.identityRead = { throw IllegalStateException("sensitive metadata") }
            rejected(RoomFailure.FAILED, f.authenticate())
            f.identityRead = {}
            assertEquals(RoomResult.Value(Unit), f.authenticate())
            f.connectionRead = { throw IllegalStateException("sensitive assertion") }
            assertNull(f.sessions.account(f.connection))
            rejected(RoomFailure.FAILED, f.authenticate())
            f.sessions.prune()
            f.connectionRead = {}
            assertEquals(f.assertion, f.sessions.account(f.connection))
        }
    }

    @Test fun expiryDuringFactSamplingCannotReturnOrCommitAnAssertion() {
        for (authenticate in listOf(false, true)) Fixture().use { f ->
            assertEquals(RoomResult.Value(Unit), f.authenticate())
            f.identityRead = { f.now = Duration.ofSeconds(10).toNanos() }
            if (authenticate) rejected(RoomFailure.EXPIRED, f.authenticate())
            else assertNull(f.sessions.account(f.connection))
            f.identityRead = {}
            rejected(RoomFailure.EXPIRED, f.authenticate())
        }
    }

    @Test fun monotonicClockWrapDoesNotRenewOrPrematurelyExpireABinding() {
        Fixture().use { f ->
            f.now = Long.MAX_VALUE - Duration.ofSeconds(5).toNanos()
            assertEquals(RoomResult.Value(Unit), f.authenticate())
            f.now += Duration.ofSeconds(9).toNanos()
            assertEquals(f.assertion, f.sessions.account(f.connection))
            f.now += Duration.ofSeconds(1).toNanos()
            assertNull(f.sessions.account(f.connection))
        }
    }

    @Test fun invalidConstructionLimitsAreRejectedWithoutSensitiveArguments() {
        Fixture().use { f ->
            for (ttl in listOf(Duration.ZERO, Duration.ofSeconds(-1), Duration.ofSeconds(Long.MAX_VALUE))) {
                assertThrows(IllegalArgumentException::class.java) {
                    EntryAuthenticationSessions(f.room, { f.live }, { f.metadata[it] }, ttl)
                }
            }
            assertThrows(IllegalArgumentException::class.java) {
                EntryAuthenticationSessions(f.room, { f.live }, { f.metadata[it] }, maxSessions = 0)
            }
        }
    }
}
