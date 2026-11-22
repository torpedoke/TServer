package tserver.launcher.cluster

import java.net.BindException
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.util.concurrent.atomic.AtomicInteger
import org.junit.jupiter.api.Assertions.assertAll
import org.junit.jupiter.api.Assertions.assertDoesNotThrow
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class RoomControlLifecycleTest {
    private val token = "control-lifecycle-test-0123456789"
    private val peerToken = "control-peer-test-012345678901234"

    @Test
    fun shortTokenDoesNotRetainBoundPort() {
        assertInvalidCredentialsReleasePort("short")
    }

    @Test
    fun reservedAdminCredentialDoesNotRetainBoundPort() {
        assertInvalidCredentialsReleasePort(token, mapOf("admin" to peerToken))
    }

    @Test
    fun duplicateCredentialsDoNotRetainBoundPort() {
        assertInvalidCredentialsReleasePort(token, mapOf("peer" to token))
    }

    @Test
    fun closeBeforeStartDoesNotAcquireListener() {
        val bind = ServerSocket().use { reservation ->
            reservation.bind(InetSocketAddress("127.0.0.1", 0))
            reservation.localSocketAddress as InetSocketAddress
        }
        RoomControlServer(bind, token) { RoomWire.ok() }.use { server ->
            assertAll(
                "An unstarted control server must not own or publish a listener",
                { assertThrows(IllegalStateException::class.java) { server.address } },
                {
                    assertDoesNotThrow {
                        ServerSocket().use { probe ->
                            probe.bind(bind)
                            // Closing must not try to create a listener while this socket owns the port.
                            server.close()
                            assertFalse(probe.isClosed)
                        }
                    }
                },
            )
            assertDoesNotThrow { server.close() }
            assertThrows(IllegalStateException::class.java) { server.start() }
            assertThrows(IllegalStateException::class.java) { server.address }
            assertDoesNotThrow { ServerSocket().use { probe -> probe.bind(bind) } }
        }
    }

    @Test
    fun startPublishesActualAddressAndCloseReleasesPort() {
        RoomControlServer(InetSocketAddress("127.0.0.1", 0), token) { RoomWire.ok() }.use { server ->
            server.start()
            val bound = server.address
            assertTrue(bound.port in 1..65535, "Port zero must resolve to the actual bound port after start")
            assertEquals("127.0.0.1", bound.address.hostAddress)
            assertThrows(BindException::class.java) {
                ServerSocket().use { probe -> probe.bind(bound) }
            }
            assertThrows(IllegalStateException::class.java) { server.start() }
            assertEquals(bound, server.address)

            server.close()
            assertEquals(bound, server.address, "Keep the actual address available for diagnostics after close")
            assertDoesNotThrow { server.close() }
            assertThrows(IllegalStateException::class.java) { server.start() }
            assertDoesNotThrow { ServerSocket().use { probe -> probe.bind(bound) } }
        }
    }

    @Test
    fun occupiedPortFailsAtStartWithoutInvokingHandler() {
        val calls = AtomicInteger()
        ServerSocket().use { occupied ->
            occupied.bind(InetSocketAddress("127.0.0.1", 0))
            val bind = occupied.localSocketAddress as InetSocketAddress
            var created: RoomControlServer? = null
            try {
                assertDoesNotThrow {
                    created = RoomControlServer(bind, token) {
                        calls.incrementAndGet()
                        RoomWire.ok()
                    }
                }
                val server = requireNotNull(created)
                assertThrows(IllegalStateException::class.java) { server.address }
                assertThrows(BindException::class.java) { server.start() }
                assertEquals(0, calls.get())
                assertFalse(occupied.isClosed, "A failed start must not close the socket that owns the port")
                assertThrows(IllegalStateException::class.java) { server.address }

                occupied.close()
                // The address is free now, but a failed instance must remain terminal rather than retry.
                assertThrows(IllegalStateException::class.java) { server.start() }
                assertDoesNotThrow { server.close() }
                assertEquals(0, calls.get())
                assertDoesNotThrow { ServerSocket().use { probe -> probe.bind(bind) } }
            } finally {
                created?.close()
            }
        }
    }

    private fun assertInvalidCredentialsReleasePort(
        suppliedToken: String,
        credentials: Map<String, String> = emptyMap(),
    ) {
        val bind = ServerSocket().use { reservation ->
            reservation.bind(InetSocketAddress("127.0.0.1", 0))
            reservation.localSocketAddress as InetSocketAddress
        }
        var unexpectedlyCreated: RoomControlServer? = null
        try {
            assertThrows(IllegalArgumentException::class.java) {
                unexpectedlyCreated = RoomControlServer(bind, suppliedToken, credentials) { RoomWire.ok() }
            }
            // One constructor attempt and one real bind per case; never retry a leaked listener.
            // On the unfixed code the inaccessible HttpServer is reclaimed when the test JVM exits.
            assertDoesNotThrow {
                ServerSocket().use { probe -> probe.bind(bind) }
            }
        } finally {
            // Keep cleanup possible even if a future regression accepts invalid credentials.
            unexpectedlyCreated?.close()
        }
    }
}
