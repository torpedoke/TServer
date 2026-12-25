package tserver.launcher.modsync

import com.google.gson.JsonObject
import com.google.gson.JsonParser
import java.io.DataInputStream
import java.io.DataOutputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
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
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import tserver.game.EXECUTION_NOT_STARTED
import tserver.game.OperationFailureCode
import tserver.game.OperationResult
import tserver.game.RejectReason
import tserver.room.AdmissionMode
import tserver.room.ClusterId
import tserver.room.CompatibilityKey
import tserver.room.ConnectionId
import tserver.room.ConnectionRef
import tserver.room.RedirectEndpoint
import tserver.room.RoomInstanceId
import tserver.room.RoomRef
import tserver.room.RoomResult
import tserver.room.ServerId
import tserver.room.ServerRef
import tserver.runtime.room.RoomAdmissionLedger

class ModSyncServiceTest {
    @TempDir lateinit var root: Path
    private val client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(3)).build()
    private var now = 0L

    private fun publicListingLedger(): RoomAdmissionLedger {
        val room = RoomRef(ServerRef(ClusterId("cluster"), ServerId("test")), RoomInstanceId("room"))
        return RoomAdmissionLedger(room, CompatibilityKey("176", "plain"),
            RedirectEndpoint("localhost", 5123), capacity = 4, mode = AdmissionMode.OPEN, nanoTime = { now })
    }

    @Test fun `public listing reports confirmed capacity and occupied seats without counting reservations`() {
        service().use { sync ->
            sync.start()
            fun listedRoom() = call(sync.endpoint(), "/servers").json().getAsJsonObject("data")
                .getAsJsonArray("list").single().asJsonObject
            fun assertUnavailable() {
                val listed = listedRoom()
                assertEquals("0", listed["available"].asString)
                assertEquals(0, listed["max_players"].asInt)
                assertEquals(0, listed["current_players"].asInt)
            }
            val scope = "session:1"
            val ledger = publicListingLedger()
            sync.attachAdmission(ledger)
            sync.observe(scope, true, emptyList(), 123)
            assertUnavailable()

            ledger.publish(true, existingOccupancy = 1, validFor = Duration.ofSeconds(5))
            val player = ConnectionRef(ledger.room, ConnectionId("player"))
            assertEquals(RoomResult.Value(Unit), ledger.claimDirect(player))
            assertEquals(RoomResult.Value(Unit), ledger.admit(player))
            assertTrue(ledger.reserveSync(scope, "ab".repeat(32)) is RoomResult.Value)
            val listed = listedRoom()
            assertEquals("1", listed["available"].asString)
            assertEquals(4, listed["max_players"].asInt)
            assertEquals(2, listed["current_players"].asInt)

            now += TimeUnit.SECONDS.toNanos(5)
            assertUnavailable()
        }
    }

    @Test fun `direct manifest reflects start gate rollback and scope replacement`() {
        service().use { sync ->
            fun manifest(): Pair<String, Boolean>? {
                ServerSocket(0, 1, InetAddress.getLoopbackAddress()).use { server ->
                    val executor = Executors.newSingleThreadExecutor()
                    try {
                        val served = executor.submit { server.accept().use(sync::serveDirect) }
                        val result = Socket(InetAddress.getLoopbackAddress(), server.localPort).use { socket ->
                            socket.soTimeout = 5000
                            DataOutputStream(socket.getOutputStream()).apply { writeInt(0); writeInt(1); flush() }
                            val input = DataInputStream(socket.getInputStream())
                            input.readInt()
                            val kind = input.readInt()
                            fun string() = input.readNBytes(input.readInt()).toString(Charsets.UTF_8)
                            if (kind == 4) { assertEquals("PREPARING", string()); null }
                            else {
                                assertEquals(2, kind); assertEquals(1, input.readInt()); string()
                                val scope = string(); assertEquals("ready", string()); scope to input.readBoolean()
                            }
                        }
                        served.get(5, TimeUnit.SECONDS)
                        return result
                    } finally { executor.shutdownNow() }
                }
            }
            sync.observe("scope:1", true, emptyList(), 123)
            assertEquals("scope:1" to true, manifest())
            sync.guardStart {
                assertEquals("scope:1" to false, manifest())
                OperationResult.Rejected(RejectReason.INVALID_STATE)
            }
            assertEquals("scope:1" to true, manifest())
            sync.observe("scope:2", false, emptyList(), null)
            assertNull(manifest())
            sync.observe("scope:2", false, emptyList(), 456)
            assertEquals("scope:2" to false, manifest())
        }
    }

    private fun source(
        name: String = "测试模组",
        directoryName: String = "mod",
        verify: () -> Unit = {},
    ): SyncSource {
        val directory = Files.createDirectories(root.resolve(directoryName))
        Files.writeString(directory.resolve("mod-info.txt"), "[mod]\ntitle: $name\n")
        Files.createDirectories(directory.resolve("units"))
        Files.writeString(directory.resolve("units/base.ini"), "[core]\nname: sample\n")
        return SyncSource(name, directory, verify)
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

    private fun assertSyncBlock(service: ModSyncService, blocker: String, pending: Int) {
        val rejection = service.guardStart { fail("Mod sync blocker must prevent start") } as OperationResult.Rejected
        assertEquals(RejectReason.INVALID_STATE, rejection.reason)
        val detail = requireNotNull(rejection.detail)
        assertEquals(OperationFailureCode.MOD_SYNC_PENDING, detail.code)
        assertEquals("mod-sync", detail.layer)
        assertEquals(mapOf(EXECUTION_NOT_STARTED to "true", "pending" to pending.toString(), "blocker" to blocker), detail.context)
    }

    private fun assertSyncStatus(
        service: ModSyncService,
        presences: Int = 0,
        connections: List<String> = emptyList(),
        reservations: Int = 0,
    ) {
        val status = service.status()
        val total = presences + connections.size + reservations
        assertEquals(total, service.syncPending())
        assertEquals(total, status["sync_pending"])
        assertEquals(mapOf("sync_presence" to presences, "sync_connection" to connections.size,
            "direct_sync_pending" to reservations), status["sync_blockers"])
    }

    private fun ready(service: ModSyncService, base: String, observe: () -> Unit = {}): JsonObject {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
        while (System.nanoTime() < deadline) {
            observe()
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

    private fun assertPackingError(service: ModSyncService, base: String, code: String) {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
        while (service.status()["status"] != "error" && System.nanoTime() < deadline) Thread.sleep(10)
        val status = service.status()
        assertEquals("error", status["status"])
        assertEquals(code, status["error_code"])
        assertTrue((status["mods"] as List<*>).isEmpty())

        val manifest = call(base, "/api/v1/rooms/${encodedKey(service)}")
        assertEquals(503, manifest.statusCode())
        assertEquals("manifest_unavailable", manifest.json()["error"].asString)
        assertEquals(code, manifest.json()["error_code"].asString)
        assertEquals(setOf("error", "error_code"), manifest.json().keySet())
        val debug = call(base, "/tserver/modsync/status")
        assertEquals(200, debug.statusCode())
        assertEquals(code, debug.json()["error_code"].asString)
        listOf(manifest, debug).forEach { response ->
            val body = response.body().toString(Charsets.UTF_8)
            assertFalse(body.contains(root.toString()))
            assertFalse(body.contains("private-source.ini"))
        }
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
            val ledger = publicListingLedger()
            service.attachAdmission(ledger)
            service.observe("room:1", true, listOf(source()), 1234L)
            ledger.publish(true, existingOccupancy = 0, validFor = Duration.ofSeconds(5))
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
            assertSyncBlock(service, "sync_presence", 1)
            assertSyncStatus(service, presences = 1)
            val connection = Any()
            assertTrue(service.allowsChecksumMismatch(connection, "Alice", "127.0.0.1"))
            assertSyncBlock(service, "sync_presence", 1)
            assertSyncStatus(service, presences = 1)
            assertEquals(listOf(mapOf("display_name" to "Alice")), service.status()["pending_connections"])
            val debug = call(base, "/tserver/modsync/status")
            assertEquals(200, debug.statusCode())
            assertEquals(1, debug.json()["sync_pending"].asInt)
            assertFalse(debug.body().toString(Charsets.UTF_8).contains(secret))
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
            assertSyncStatus(service)

            val second = putPeer(base, service, "p2", "Bob", "downloading")
            assertEquals(201, second.statusCode())
            val secondSecret = second.json()["peer_secret"].asString
            var starts = 0
            assertSyncBlock(service, "sync_presence", 1)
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
            assertSyncBlock(service, "sync_connection", 1)
            assertSyncStatus(service, connections = listOf("Alice"))
            service.connectionClosed(Any())
            assertSyncBlock(service, "sync_connection", 1)
            service.connectionClosed(connection)
            assertSyncStatus(service)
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
            assertSyncBlock(service, "sync_presence", 2)
            assertSyncStatus(service, presences = 2)
            assertTrue(service.deletePeer(service.roomKey(), "p1", peer.peerSecret, null))
            assertTrue(service.allowsChecksumMismatch(Any(), "Alice", "127.0.0.1"))
            assertSyncBlock(service, "sync_presence", 1)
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
            assertSyncBlock(service, "sync_connection", 1)
            assertThrows(RuntimeException::class.java) {
                service.upsertPeer(service.roomKey(), "p1", ModSyncService.PeerUpdate("Alice", "synced"), "wrong", "127.0.0.1")
            }
            assertThrows(RuntimeException::class.java) {
                service.upsertPeer(service.roomKey(), "p1", ModSyncService.PeerUpdate("Alice", "synced"), secret, "127.0.0.2")
            }
            assertThrows(RuntimeException::class.java) {
                service.upsertPeer(service.roomKey(), "p1", ModSyncService.PeerUpdate("Bob", "synced"), secret, "127.0.0.1")
            }
            val restored = service.upsertPeer(service.roomKey(), "p1", ModSyncService.PeerUpdate("Alice", "applying"), secret, "127.0.0.1")!!
            assertEquals(secret, restored.peerSecret)
            assertSyncBlock(service, "sync_presence", 1)
            now = TimeUnit.SECONDS.toNanos(46)
            assertSyncBlock(service, "sync_connection", 1)
            service.upsertPeer(service.roomKey(), "p1", ModSyncService.PeerUpdate("Alice", "synced"), secret, "127.0.0.1")
            assertEquals(OperationResult.Accepted, service.guardStart { OperationResult.Accepted })
        }
    }

    @Test
    fun `an unrelated same name presence cannot cover or release an admitted connection`() {
        service().use { service ->
            service.observe("room:1", true, emptyList(), 42L)
            val peer = service.upsertPeer(service.roomKey(), "p1", ModSyncService.PeerUpdate("Alice", "joining"), null, "127.0.0.1")!!
            val connection = Any()
            assertTrue(service.allowsChecksumMismatch(connection, "Alice", "127.0.0.1"))
            assertTrue(service.deletePeer(service.roomKey(), "p1", peer.peerSecret, null))

            val other = service.upsertPeer(service.roomKey(), "p2", ModSyncService.PeerUpdate("Alice", "joining"), null, "127.0.0.1")!!
            assertSyncBlock(service, "sync_presence", 2)
            assertSyncStatus(service, presences = 1, connections = listOf("Alice"))
            service.upsertPeer(service.roomKey(), "p2", ModSyncService.PeerUpdate("Alice", "synced"), other.peerSecret, "127.0.0.1")
            assertSyncBlock(service, "sync_connection", 1)
            service.connectionClosed(connection)
            assertEquals(OperationResult.Accepted, service.guardStart { OperationResult.Accepted })
        }
    }

    @Test
    fun `individually packable sources with duplicate display names fail closed without renaming`() {
        val calls = AtomicInteger()
        val sources = listOf(
            source("重复模组", "first-mod") { calls.incrementAndGet() },
            source("重复模组", "second-mod") { calls.incrementAndGet() },
        )
        // 两个来源自身都能打包；失败原因只能是组合后的显示名歧义，不是源不可读。
        sources.forEach { source ->
            service().use { service ->
                val base = "http://127.0.0.1:${service.start()!!.port}"
                service.observe("single", true, listOf(source), 42L)
                val descriptor = ready(service, base)["mods"].asJsonArray.single().asJsonObject
                assertEquals(source.name, descriptor["name"].asString)
                assertEquals(200, call(base, "/api/v1/files/${descriptor["sha256"].asString}").statusCode())
            }
        }
        val verified = calls.get()
        assertEquals(4, verified) // 每个来源在打包前后各验证一次。
        service().use { service ->
            val base = "http://127.0.0.1:${service.start()!!.port}"
            service.observe("room:1", true, sources, 42L)
            assertPackingError(service, base, "duplicate_mod_name")
            assertEquals(verified, calls.get())

            repeat(20) {
                service.observe("room:1", true, listOf(sources.first()), 42L)
                Thread.sleep(5)
            }
            service.observe("room:1", true, emptyList(), 42L)
            assertPackingError(service, base, "duplicate_mod_name")
            assertEquals(verified, calls.get())

            val manifest = ready(service, base) {
                service.observe("room:2", true, listOf(sources.first()), 42L)
            }
            assertEquals("重复模组", manifest["mods"].asJsonArray.single().asJsonObject["name"].asString)
            assertFalse(service.status().containsKey("error_code"))
            assertEquals(verified + 2, calls.get())
        }
    }

    @Test
    fun `more than 64 distinct display names report the count limit without preparing sources`() {
        val calls = AtomicInteger()
        val sources = List(65) { index ->
            source("Mod $index", "mod-$index") { calls.incrementAndGet() }
        }
        service().use { service ->
            val base = "http://127.0.0.1:${service.start()!!.port}"
            service.observe("room:1", true, sources, 42L)
            assertPackingError(service, base, "mod_count_exceeded")
            assertEquals(0, calls.get())
        }
    }

    @Test
    fun `invalid display names use a safe classification without exposing the name`() {
        val calls = AtomicInteger()
        val valid = source(verify = { calls.incrementAndGet() })
        val invalidNames = listOf(
            "", "   ", "x".repeat(513), "invalid\nname", "${root.resolve("private-source.ini")}\u0000",
        )
        invalidNames.forEach { name ->
            service().use { service ->
                val base = "http://127.0.0.1:${service.start()!!.port}"
                service.observe("room:1", true, listOf(valid.copy(name = name)), 42L)
                assertPackingError(service, base, "invalid_mod_name")
            }
        }
        assertEquals(0, calls.get())
    }

    @Test
    fun `two valid sources keep their exact TXJS artifact names`() {
        val sources = listOf(source("Zulu Mod", "zulu"), source("Alpha 模组", "alpha"))
        service().use { service ->
            val base = "http://127.0.0.1:${service.start()!!.port}"
            service.observe("room:1", true, sources, 42L)
            val manifest = ready(service, base)
            val descriptors = manifest["mods"].asJsonArray.map { it.asJsonObject }
            assertEquals(sources.map { it.name }.sorted(), descriptors.map { it["name"].asString })
            assertEquals(42L, manifest["host_units_checksum"].asLong)
            assertFalse(manifest.has("error_code"))
            assertFalse(service.status().containsKey("error_code"))
            descriptors.forEach { descriptor ->
                assertEquals(setOf("name", "size", "sha256"), descriptor.keySet())
                val download = call(base, "/api/v1/files/${descriptor["sha256"].asString}")
                assertEquals(200, download.statusCode())
                assertEquals(descriptor["size"].asLong, download.body().size.toLong())
            }
        }
    }

    @Test
    fun `unknown packing errors are safe and wait for a new room scope before recovery`() {
        val calls = AtomicInteger()
        val fail = AtomicBoolean(true)
        val source = source(verify = {
            calls.incrementAndGet()
            // 即使异常 message 看起来像机器码，也不能按它分类或公开源路径。
            check(!fail.get()) { "duplicate_mod_name: ${root.resolve("private-source.ini")}" }
        })
        service().use { service ->
            val base = "http://127.0.0.1:${service.start()!!.port}"
            service.observe("room:1", true, listOf(source), 42L)
            assertPackingError(service, base, "pack_failed")
            assertEquals(1, calls.get())
            fail.set(false)
            repeat(20) { service.observe("room:1", true, listOf(source), 42L); Thread.sleep(5) }
            service.observe("room:1", true, emptyList(), 42L)
            assertPackingError(service, base, "pack_failed")
            assertEquals(1, calls.get())

            val manifest = ready(service, base) { service.observe("room:2", true, listOf(source), 42L) }
            assertEquals(source.name, manifest["mods"].asJsonArray.single().asJsonObject["name"].asString)
            assertEquals(3, calls.get())
            assertFalse(service.status().containsKey("error_code"))
        }
    }
    @Test fun combinedAdmissionAndModSyncGuardDoesNotRelatchARejectedHandshake() {
        service().use { sync ->
            val room = tserver.room.RoomRef(tserver.room.ServerRef(tserver.room.ClusterId("c"), tserver.room.ServerId("s")),
                tserver.room.RoomInstanceId("room"))
            val ledger = tserver.runtime.room.RoomAdmissionLedger(room, tserver.room.CompatibilityKey("176", "test"),
                tserver.room.RedirectEndpoint("127.0.0.1", 5123), 2, accepting = true, mode = tserver.room.AdmissionMode.OPEN)
            fun connection(id: String) = tserver.room.ConnectionRef(room, tserver.room.ConnectionId(id))
            sync.attachAdmission(ledger)
            sync.observe("scope", true, emptyList(), 123)
            val guard = tserver.runtime.room.StartAdmissionGuard(ledger)
            for (admit in listOf(true, false)) {
                val pending = connection("pending-" + admit)
                assertEquals(tserver.room.RoomResult.Value(Unit), ledger.claimDirect(pending))
                val rejection = guard.start { sync.guardStart { fail("Pending handshake must not start") } } as OperationResult.Rejected
                assertEquals(tserver.game.OperationFailureCode.HANDSHAKES_PENDING, rejection.detail?.code)
                assertFalse(ledger.startInProgress())
                if (admit) assertEquals(tserver.room.RoomResult.Value(Unit), ledger.admit(pending)) else ledger.left(pending)
                ledger.publish(true, 0)
                val next = connection("next-" + admit)
                assertEquals(tserver.room.RoomResult.Value(Unit), ledger.claimDirect(next))
                ledger.left(next); ledger.left(pending)
            }
            // The accepted path calls beginStart only once. A nested ModSync gate must not
            // misinterpret the outer gate as another start or release its ownership.
            var calls = 0
            assertEquals(OperationResult.Accepted, guard.start { sync.guardStart { calls++; OperationResult.Accepted } })
            assertEquals(1, calls); assertTrue(ledger.startInProgress())
            ledger.publish(true, 0)
            assertEquals(tserver.room.RoomResult.Rejected(tserver.room.RoomFailure.NOT_READY), ledger.claimDirect(connection("late")))
        }
    }

    @Test fun syncLeaseRejectsWithConcreteReasonAndDoesNotCloseOrdinaryAdmission() {
        service().use { sync ->
            val room = tserver.room.RoomRef(tserver.room.ServerRef(tserver.room.ClusterId("c"), tserver.room.ServerId("s")),
                tserver.room.RoomInstanceId("room"))
            val ledger = tserver.runtime.room.RoomAdmissionLedger(room, tserver.room.CompatibilityKey("176", "test"),
                tserver.room.RedirectEndpoint("127.0.0.1", 5123), 2, accepting = true, mode = tserver.room.AdmissionMode.OPEN,
                nanoTime = { now })
            sync.attachAdmission(ledger); sync.observe("scope", true, emptyList(), 123)
            val token = "a".repeat(64)
            assertTrue(ledger.reserveSync("scope", token) is tserver.room.RoomResult.Value)
            assertSyncBlock(sync, "direct_sync_pending", 1)
            assertSyncStatus(sync, reservations = 1)
            val guard = tserver.runtime.room.StartAdmissionGuard(ledger)
            val rejection = guard.start { sync.guardStart { fail("Sync reservation must block start") } } as OperationResult.Rejected
            assertEquals(tserver.game.OperationFailureCode.MOD_SYNC_PENDING, rejection.detail?.code)
            assertEquals("1", rejection.detail?.context?.get("pending"))
            assertFalse(ledger.startInProgress())

            val peer = sync.upsertPeer(sync.roomKey(), "p1", ModSyncService.PeerUpdate("Alice", "joining"), null, "127.0.0.1")!!
            val connection = Any()
            assertTrue(sync.allowsChecksumMismatch(connection, "Alice", "127.0.0.1"))
            assertTrue(sync.deletePeer(sync.roomKey(), "p1", peer.peerSecret, null))
            assertSyncBlock(sync, "sync_connection", 2)
            assertSyncStatus(sync, connections = listOf("Alice"), reservations = 1)
            ledger.releaseSync("scope", token)
            assertSyncBlock(sync, "sync_connection", 1)
            sync.connectionClosed(connection)
            assertSyncStatus(sync)

            assertTrue(ledger.reserveSync("scope", "b".repeat(64)) is tserver.room.RoomResult.Value)
            assertSyncBlock(sync, "direct_sync_pending", 1)
            now = TimeUnit.MILLISECONDS.toNanos(tserver.runtime.room.RoomAdmissionLedger.SYNC_TTL_MILLIS)
            assertSyncStatus(sync)
            assertEquals(OperationResult.Accepted, guard.start { sync.guardStart { OperationResult.Accepted } })
        }
    }

}
