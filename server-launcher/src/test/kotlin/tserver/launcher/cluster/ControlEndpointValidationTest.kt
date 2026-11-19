package tserver.launcher.cluster

import java.net.URI
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test

class ControlEndpointValidationTest {
    private val token = "control-endpoint-test-0123456789"

    @Test
    fun clusterUrlAcceptsIpv6Loopback() {
        val text = "http://[::1]:5123"
        assertEquals(URI(text), ClusterConfiguration.uri(text))
    }

    @Test
    fun controlClientAcceptsIpv6Loopback() {
        // Construct and close only; the host does not need an IPv6 listener or connectivity.
        RoomControlClient(URI("http://[::1]:5123"), token).use { }
    }

    @Test
    fun ipv4AndLocalhostHttpRemainAccepted() {
        for (text in listOf("http://127.0.0.1:5123", "http://localhost:5123")) {
            assertEquals(URI(text), ClusterConfiguration.uri(text))
            RoomControlClient(URI(text), token).use { }
        }
    }

    @Test
    fun nonLoopbackHttpRemainsRejected() {
        for (text in listOf("http://[::2]:5123", "http://203.0.113.20:5123")) {
            assertThrows(IllegalArgumentException::class.java) { ClusterConfiguration.uri(text) }
            assertThrows(IllegalArgumentException::class.java) {
                RoomControlClient(URI(text), token).use { }
            }
        }
    }
}
