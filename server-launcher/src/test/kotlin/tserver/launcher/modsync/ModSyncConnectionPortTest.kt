package tserver.launcher.modsync

import com.google.gson.JsonParser
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.file.Path
import java.util.Properties

class ModSyncConnectionPortTest {
    @TempDir lateinit var root: Path

    @Test fun `connection override is optional and validates the full port range`() {
        assertNull(ModSyncConfiguration.load(Properties(), 5124).connectPort)
        for (port in listOf("1", "5123", "65535")) {
            assertEquals(port.toInt(), ModSyncConfiguration.load(Properties().apply {
                setProperty("mods.sync.connect_port", port)
            }, 5124).connectPort)
        }
        for (port in listOf("", "0", "-1", "65536", "5123/path", "1.5")) {
            assertThrows(IllegalArgumentException::class.java) {
                ModSyncConfiguration.load(Properties().apply { setProperty("mods.sync.connect_port", port) }, 5124)
            }
        }
    }

    @Test fun `public listing uses Entry but Direct and diagnostics keep the actual game endpoint`() {
        val config = ModSyncConfiguration(port = 0, bindAddress = "127.0.0.1",
            advertiseHost = "127.0.0.1", connectPort = 5123)
        ModSyncService(config, 5124, root.resolve("cache")).use { sync ->
            val address = requireNotNull(sync.start())
            sync.observe("game-lobby", true, emptyList(), 123L)
            val response = HttpClient.newHttpClient().send(HttpRequest.newBuilder(
                URI.create("http://127.0.0.1:" + address.port + "/servers")).build(), HttpResponse.BodyHandlers.ofString())
            assertEquals(200, response.statusCode())
            val entry = JsonParser.parseString(response.body()).asJsonObject["data"].asJsonObject["list"].asJsonArray.single().asJsonObject
            assertEquals("127.0.0.1:5123", entry["ip"].asString)
            assertEquals("127.0.0.1:5124", sync.status()["game_endpoint"])
            assertEquals("127.0.0.1:5123", sync.status()["connect_endpoint"])
        }
    }

    @Test fun `unconfigured standalone services retain their old connection endpoint`() {
        ModSyncService(ModSyncConfiguration(enabled = false, advertiseHost = "127.0.0.1"), 5124,
            root.resolve("standalone")).use { sync ->
            assertEquals("127.0.0.1:5124", sync.status()["game_endpoint"])
            assertEquals("127.0.0.1:5124", sync.status()["connect_endpoint"])
        }
    }
}
