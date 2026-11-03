package tserver.launcher.modsync

import com.google.gson.JsonObject
import com.google.gson.JsonParser
import java.net.URI
import java.net.URLEncoder
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.file.Files
import java.nio.file.Path
import java.time.Duration
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import tserver.game.OperationResult
import tserver.game.RejectReason

class ModSyncServiceTest {
    @TempDir lateinit var root: Path
    private val client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(3)).build()
    private var now = 0L

    private fun source(): SyncSource {
        val directory = Files.createDirectories(root.resolve("mod"))
        Files.writeString(directory.resolve("mod-info.txt"), "[mod]\ntitle: 测试模组\n")
        Files.createDirectories(directory.resolve("units"))
        Files.writeString(directory.resolve("units/base.ini"), "[core]\nname: sample\n")
        return SyncSource("测试模组", directory) { }
    }

    private fun service(port: Int = 0): ModSyncService = ModSyncService(
        ModSyncConfiguration(
            enabled = true,
            bindAddress = "127.0.0.1",
            port = port,
            advertiseHost = "127.0.0.1",
            roomName = "测试服",
            serverId = "test-server",
            publicList = true,
        ),
        gamePort = 5123,
        cache = root.resolve("cache"),
        clock = { now },
    )

    private fun call(
        base: String,
        route: String,
        method: String = "GET",
        body: String? = null,
        headers: Map<String, String> = emptyMap(),
    ): HttpResponse<ByteArray> {
        val request = HttpRequest.newBuilder(URI.create(base + route))
            .timeout(Duration.ofSeconds(5))
            // 原版 TXJS 不发送 TServer 专用能力头；User-Agent 也不参与授权。
            .header("User-Agent", "TXJS/1.6.4")
        if (body != null) request.header("Content-Type", "application/json")
        headers.forEach { (name, value) -> request.header(name, value) }
        request.method(
            method,
            body?.let { HttpRequest.BodyPublishers.ofString(it) } ?: HttpRequest.BodyPublishers.noBody(),
        )
        return client.send(request.build(), HttpResponse.BodyHandlers.ofByteArray())
    }

    private fun HttpResponse<ByteArray>.json(): JsonObject =
        JsonParser.parseString(body().toString(Charsets.UTF_8)).asJsonObject

    private fun encodedKey(service: ModSyncService): String =
        URLEncoder.encode(service.roomKey(), Charsets.UTF_8)

    private fun ready(service: ModSyncService, base: String): JsonObject {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
        while (System.nanoTime() < deadline) {
            val response = call(base, "/api/v1/rooms/${encodedKey(service)}")
            if (response.statusCode() == 200) {
                val parsed = response.json()
                if (parsed["status"].asString == "ready") return parsed
            }
            Thread.sleep(10)
        }
        fail<Unit>("Mod packing did not finish")
        error("unreachable")
    }

    private fun putPeer(
        base: String,
        service: ModSyncService,
        id: String,
        name: String,
        phase: String,
        secret: String? = null,
    ): HttpResponse<ByteArray> = call(
        base,
        "/api/v1/rooms/${encodedKey(service)}/peers/$id",
        method = "PUT",
        body = """{"display_name":"$name","phase":"$phase","current_mod_name":"","current_bytes":0,"current_total":0,"mod_index":0,"mod_count":1}""",
        headers = if (secret == null) emptyMap() else mapOf("X-Peer-Secret" to secret),
    )

    @Test
    fun `stock TXJS list sid discovery manifest and range download work without capability headers`() {
        service().use { service ->
            val address = service.start()!!
            val base = "http://127.0.0.1:${address.port}"
            service.observe("room:1", true, listOf(source()), 1234L)
            val manifest = ready(service, base)

            assertEquals(1234L, manifest["host_units_checksum"].asLong)
            assertEquals("176", manifest["game_version"].asString)
            val descriptor = manifest["mods"].asJsonArray.single().asJsonObject
            assertEquals("测试模组", descriptor["name"].asString)
            val hash = descriptor["sha256"].asString
            assertEquals(64, hash.length)

            val list = call(base, "/servers?page=1&page_size=100").json()["data"].asJsonObject
            val entry = list["list"].asJsonArray.single().asJsonObject
            assertEquals("test-server", entry["server_id"].asString)
            assertEquals("127.0.0.1:5123", entry["ip"].asString)
            assertEquals("1", entry["available"].asString)
            assertEquals(200, call(base, "/health").statusCode())
            assertEquals(200, call(base, "/servers/room-types").statusCode())

            val fileRoute = "/api/v1/files/$hash"
            val download = call(base, fileRoute)
            assertEquals(200, download.statusCode())
            assertEquals(descriptor["size"].asLong, download.body().size.toLong())
            assertEquals(
                hash,
                java.security.MessageDigest.getInstance("SHA-256").digest(download.body())
                    .joinToString("") { "%02x".format(it) },
            )
            val ranged = call(base, fileRoute, headers = mapOf("Range" to "bytes=4-15"))
            assertEquals(206, ranged.statusCode())
            assertArrayEquals(download.body().copyOfRange(4, 16), ranged.body())
            assertEquals(
                206,
                call(base, fileRoute, method = "HEAD", headers = mapOf("Range" to "bytes=4-15")).statusCode(),
            )
        }
    }

    @Test
    fun `presence drives checksum admission peer redaction and start gate`() {
        service().use { service ->
            val address = service.start()!!
            val base = "http://127.0.0.1:${address.port}"
            service.observe("room:1", true, listOf(source()), 42L)
            ready(service, base)

            val first = putPeer(base, service, "p1", "Alice", "joining")
            assertEquals(201, first.statusCode())
            val secret = first.json()["peer_secret"].asString
            val connection = Any()
            assertTrue(service.allowsChecksumMismatch(connection, "Alice", "127.0.0.1"))
            assertFalse(service.allowsChecksumMismatch(Any(), "Alice", "127.0.0.2"))
            assertFalse(service.allowsChecksumMismatch(Any(), "Alice", null))
            assertFalse(service.allowsChecksumMismatch(Any(), "Bob", "127.0.0.1"))
            assertEquals(403, putPeer(base, service, "p1", "Alice", "synced", "wrong").statusCode())

            val peerList = call(
                base,
                "/api/v1/rooms/${encodedKey(service)}/peers",
                headers = mapOf("X-Peer-Secret" to secret),
            )
            assertEquals(200, peerList.statusCode())
            assertFalse(peerList.json()["peers"].asJsonArray.single().asJsonObject.has("ip"))

            assertEquals(200, putPeer(base, service, "p1", "Alice", "synced", secret).statusCode())
            assertFalse(service.allowsChecksumMismatch(connection, "Alice", "127.0.0.1"))

            val second = putPeer(base, service, "p2", "Bob", "downloading")
            assertEquals(201, second.statusCode())
            val secondSecret = second.json()["peer_secret"].asString
            var starts = 0
            val blocked = service.guardStart {
                starts += 1
                OperationResult.Accepted
            }
            assertEquals(tserver.game.OperationFailureCode.MOD_SYNC_PENDING, (blocked as OperationResult.Rejected).detail?.code)
            assertEquals(0, starts)
            assertEquals(200, putPeer(base, service, "p2", "Bob", "synced", secondSecret).statusCode())

            assertEquals(OperationResult.Accepted, service.guardStart {
                starts += 1
                OperationResult.Accepted
            })
            assertEquals(1, starts)
            assertTrue(
                call(base, "/servers?page=1&page_size=100").json()["data"]
                    .asJsonObject["list"].asJsonArray.size() == 0,
            )
        }
    }

    @Test
    fun `peer secret delete and TTL are enforced`() {
        service().use { service ->
            val address = service.start()!!
            val base = "http://127.0.0.1:${address.port}"
            service.observe("room:1", true, listOf(source()), 1L)
            ready(service, base)
            val created = putPeer(base, service, "p1", "Alice", "joining").json()
            val secret = created["peer_secret"].asString
            assertEquals(
                403,
                call(
                    base,
                    "/api/v1/rooms/${encodedKey(service)}/peers/p1",
                    method = "DELETE",
                    headers = mapOf("X-Peer-Secret" to "$secret-wrong"),
                ).statusCode(),
            )
            now = TimeUnit.SECONDS.toNanos(46)
            assertFalse(service.allowsChecksumMismatch(Any(), "Alice", "127.0.0.1"))
            assertEquals(200, call(
                base,
                "/api/v1/rooms/${encodedKey(service)}/peers/p1",
                method = "DELETE",
                headers = mapOf("X-Peer-Secret" to secret),
            ).statusCode())
        }
    }

    @Test
    fun `missing room and invalid phase fail closed`() {
        service().use { service ->
            val address = service.start()!!
            val base = "http://127.0.0.1:${address.port}"
            assertEquals(404, call(base, "/api/v1/rooms/sid%3Amissing").statusCode())
            service.observe("room:1", true, listOf(source()), 1L)
            ready(service, base)
            assertEquals(400, putPeer(base, service, "p1", "Alice", "unknown-phase").statusCode())
        }
    }

    @Test
    fun `preparing manifest still names mods so clients do not plain-join an empty room`() {
        val blocker = CountDownLatch(1)
        val directory = Files.createDirectories(root.resolve("slow-mod"))
        Files.writeString(directory.resolve("mod-info.txt"), "[mod]\ntitle: slow\n")
        val slow = SyncSource("Slow Mod", directory) {
            check(blocker.await(2, TimeUnit.SECONDS)) { "test source timed out" }
        }
        service().use { service ->
            val address = service.start()!!
            val base = "http://127.0.0.1:${address.port}"
            service.observe("room:1", true, listOf(slow), 99L)
            val preparing = call(base, "/api/v1/rooms/${encodedKey(service)}").json()
            assertEquals("preparing", preparing["status"].asString)
            val descriptor = preparing["mods"].asJsonArray.single().asJsonObject
            assertEquals("Slow Mod", descriptor["name"].asString)
            assertEquals(0L, descriptor["size"].asLong)
            blocker.countDown()
            assertEquals("ready", ready(service, base)["status"].asString)
        }
    }

    @Test
    fun `expired presence cannot unblock an admitted connection until that exact connection closes`() {
        service().use { service ->
            service.observe("room:1", true, emptyList(), 42L)
            service.upsertPeer(service.roomKey(), "p1", ModSyncService.PeerUpdate("Alice", "downloading"), null, "127.0.0.1")
            val connection = Any()
            assertTrue(service.allowsChecksumMismatch(connection, "Alice", "127.0.0.1"))
            now = TimeUnit.SECONDS.toNanos(46)
            assertEquals(tserver.game.OperationFailureCode.MOD_SYNC_PENDING, (service.guardStart { OperationResult.Accepted } as OperationResult.Rejected).detail?.code)
            service.connectionClosed(Any())
            assertEquals(tserver.game.OperationFailureCode.MOD_SYNC_PENDING, (service.guardStart { OperationResult.Accepted } as OperationResult.Rejected).detail?.code)
            service.connectionClosed(connection)
            assertEquals(OperationResult.Accepted, service.guardStart { OperationResult.Accepted })
        }
    }

    @Test
    fun `a peer cannot bind two connections and ambiguous same name peers are rejected`() {
        service().use { service ->
            service.observe("room:1", true, emptyList(), 42L)
            val peer = service.upsertPeer(service.roomKey(), "p1", ModSyncService.PeerUpdate("Alice", "joining"), null, "127.0.0.1")!!
            val first = Any()
            assertTrue(service.allowsChecksumMismatch(first, "Alice", "127.0.0.1"))
            assertFalse(service.allowsChecksumMismatch(Any(), "Alice", "127.0.0.1"))
            service.connectionClosed(first)
            service.upsertPeer(service.roomKey(), "p2", ModSyncService.PeerUpdate("Alice", "joining"), null, "127.0.0.1")
            assertFalse(service.allowsChecksumMismatch(Any(), "Alice", "127.0.0.1"))
            assertTrue(service.deletePeer(service.roomKey(), "p1", peer.peerSecret, null))
            assertTrue(service.allowsChecksumMismatch(Any(), "Alice", "127.0.0.1"))
        }
    }

    @Test
    fun `deleted or expired presence can recover only with its secret and finish syncing`() {
        service().use { service ->
            service.observe("room:1", true, emptyList(), 42L)
            val initial = service.upsertPeer(service.roomKey(), "p1", ModSyncService.PeerUpdate("Alice", "applying"), null, "127.0.0.1")!!
            val secret = initial.peerSecret!!
            val connection = Any()
            assertTrue(service.allowsChecksumMismatch(connection, "Alice", "127.0.0.1"))
            assertTrue(service.deletePeer(service.roomKey(), "p1", secret, null))
            assertEquals(tserver.game.OperationFailureCode.MOD_SYNC_PENDING, (service.guardStart { OperationResult.Accepted } as OperationResult.Rejected).detail?.code)
            assertThrows(RuntimeException::class.java) {
                service.upsertPeer(service.roomKey(), "p1", ModSyncService.PeerUpdate("Alice", "synced"), "wrong", "127.0.0.1")
            }
            val restored = service.upsertPeer(service.roomKey(), "p1", ModSyncService.PeerUpdate("Alice", "applying"), secret, "127.0.0.1")!!
            assertEquals(secret, restored.peerSecret)
            now = TimeUnit.SECONDS.toNanos(46)
            assertEquals(tserver.game.OperationFailureCode.MOD_SYNC_PENDING, (service.guardStart { OperationResult.Accepted } as OperationResult.Rejected).detail?.code)
            service.upsertPeer(service.roomKey(), "p1", ModSyncService.PeerUpdate("Alice", "synced"), secret, "127.0.0.1")
            assertEquals(OperationResult.Accepted, service.guardStart { OperationResult.Accepted })
        }
    }

    @Test
    fun `failed packing waits for a new room scope before retrying`() {
        val calls = AtomicInteger()
        val directory = Files.createDirectory(root.resolve("bad-mod"))
        val bad = SyncSource("Bad Mod", directory) { calls.incrementAndGet(); error("invalid source") }
        service().use { service ->
            fun awaitCalls(count: Int) {
                val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
                while (calls.get() < count && System.nanoTime() < deadline) Thread.sleep(10)
                assertTrue(calls.get() >= count)
            }
            service.observe("room:1", true, listOf(bad), 42L)
            awaitCalls(1)
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
            while (service.status()["status"] != "error" && System.nanoTime() < deadline) Thread.sleep(10)
            assertEquals("error", service.status()["status"])
            repeat(20) { service.observe("room:1", true, listOf(bad), 42L); Thread.sleep(5) }
            assertEquals(1, calls.get())
            service.observe("room:2", true, listOf(bad), 42L)
            awaitCalls(2)
        }
    }
}
