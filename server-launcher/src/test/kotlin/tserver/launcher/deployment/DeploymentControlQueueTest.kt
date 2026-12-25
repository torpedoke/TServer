package tserver.launcher.deployment

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import tserver.launcher.cluster.RoomControlClient
import tserver.launcher.cluster.RoomWire
import tserver.launcher.cluster.str
import tserver.room.ClusterId
import tserver.room.ServerId
import tserver.room.ServerRef
import java.net.URI
import java.nio.file.Path
import java.util.concurrent.TimeUnit

class DeploymentControlQueueTest {
    @Test
    fun `a queue rejection leaves the request id available for retry`(@TempDir root: Path) {
        val config = DeploymentConfiguration(
            ServerRef(ClusterId("test"), ServerId("deployment")), "127.0.0.1", 0, "127.0.0.1",
            "deployment-queue-test-0123456789", emptyList(), emptyList(),
        )
        DeploymentRuntime(config, root).use { deployment ->
            val address = deployment.startControl()
            RoomControlClient(URI("http://127.0.0.1:${address.port}"), config.token).use { client ->
                val request = RoomWire.obj("spec" to "missing-0")
                fun open(id: String) = client.call("open", request, id).get(5, TimeUnit.SECONDS).str("status")
                repeat(64) { assertEquals("OUTCOME_UNKNOWN", open("fill-$it")) }
                assertEquals("LIMIT_REACHED", open("retry"))
                val status = client.call("operation", RoomWire.obj("operationId" to "retry"))
                assertEquals("NOT_FOUND", status.get(5, TimeUnit.SECONDS).str("status"))
                deployment.step()
                assertEquals("OUTCOME_UNKNOWN", open("retry"))
                repeat(8) { deployment.step() }
                assertEquals("NOT_FOUND", open("retry"))
                assertEquals("KEY_CONFLICT", client.call("open", RoomWire.obj("spec" to "different-0"), "retry")
                    .get(5, TimeUnit.SECONDS).str("status"))
            }
        }
    }
}
