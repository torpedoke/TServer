package tserver.launcher.deployment

import tserver.launcher.cluster.DurableControlStore
import java.net.BindException
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.nio.file.Files
import java.nio.file.Path
import org.junit.jupiter.api.Assertions.assertAll
import org.junit.jupiter.api.Assertions.assertDoesNotThrow
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import tserver.room.ClusterId
import tserver.room.CompatibilityKey
import tserver.room.EntryMode
import tserver.room.RoomRole
import tserver.room.ServerId
import tserver.room.ServerRef

class DeploymentStartupCleanupTest {
    @TempDir lateinit var root: Path

    @Test
    fun webBindFailureReleasesDeploymentResources() {
        ServerSocket().use { occupiedWeb ->
            occupiedWeb.bind(InetSocketAddress("127.0.0.1", 0))
            val controlBind = ServerSocket().use { reservation ->
                reservation.bind(InetSocketAddress("127.0.0.1", 0))
                reservation.localSocketAddress as InetSocketAddress
            }
            val webConfig = root.resolve("config/web.properties")
            Files.createDirectories(webConfig.parent)
            Files.writeString(webConfig, """
                web.enabled=true
                web.bind=127.0.0.1
                web.port=${occupiedWeb.localPort}
                web.token=deployment-web-test-0123456789
            """.trimIndent() + "\n", Charsets.UTF_8)
            val configuration = DeploymentConfiguration(
                server = ServerRef(ClusterId("startup-test"), ServerId("deployment")),
                bind = "127.0.0.1",
                port = controlBind.port,
                publicHost = "127.0.0.1",
                token = "deployment-control-test-0123456789",
                rooms = listOf(DeployedRoom(
                    id = "entry",
                    port = 5123,
                    capacity = 10,
                    compatibility = CompatibilityKey("official115", "base"),
                    pools = emptySet(),
                    role = RoomRole.ENTRY,
                    mode = EntryMode.REDIRECT,
                    backend = "PROTOCOL",
                    routePool = null,
                    min = 0,
                    max = 1,
                    modSyncPort = 0,
                )),
                peers = emptyList(),
            )
            // No engine or room worker is needed: the occupied Web listener fails before the loop.
            val deployment = DeploymentRuntime(configuration, root)
            var failure: Throwable? = null
            try {
                assertThrows(BindException::class.java) { deployment.run() }
                // Probe both resources before the test performs any fallback cleanup.
                assertAll(
                    "A failed deployment startup must release the resources it already owns",
                    {
                        assertDoesNotThrow {
                            DurableControlStore(root.resolve("data/control.sqlite")).use { }
                        }
                    },
                    {
                        assertDoesNotThrow {
                            ServerSocket().use { probe -> probe.bind(controlBind) }
                        }
                    },
                )
            } catch (error: Throwable) {
                failure = error
                throw error
            } finally {
                // RED must not leave the database lock or reachable deployment resources behind.
                // Do not close again after success: the current control store is not idempotent.
                failure?.let { primary ->
                    try {
                        deployment.close()
                    } catch (cleanupError: Throwable) {
                        if (cleanupError !== primary) primary.addSuppressed(cleanupError)
                    }
                }
            }
        }
    }
}
