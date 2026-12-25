package tserver.launcher.cluster

import com.google.gson.JsonArray
import com.google.gson.JsonObject
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import tserver.room.*
import tserver.runtime.room.*
import java.net.*
import java.nio.file.Path
import java.sql.DriverManager
import java.time.Duration
import java.util.concurrent.TimeUnit

class ClusterRecoveryTest {
    private val admin = "admin-control-test-012345678901234"
    private val memberToken = "member-control-test-012345678901234"
    private val callback = "callback-control-test-012345678901234"
    private val cluster = ClusterId("main")
    private val serverRef = ServerRef(cluster,ServerId("server"))
    private val room = RoomRef(serverRef,RoomInstanceId("game"))
    private val entry = RoomRef(serverRef,RoomInstanceId("entry"))
    private val key = CompatibilityKey("official115","base")
    private fun rooms() = JsonArray().apply {
        add(RoomWire.descriptor(RoomDescriptor(room,GameRoomSpec(RoomSpecId("game"),key),RoomLifecycle.READY,GamePhase.LOBBY,
            AdmissionMode.OPEN,RoomCapacity(1,0,0),RedirectEndpoint("localhost",5123),setOf(RoomCapability.REDIRECT),setOf(PoolId("default")))).apply {
            addProperty("sampleSchema", 1); addProperty("sampleSequence", 1); addProperty("sampleRemainingNanos", TimeUnit.SECONDS.toNanos(5))
        })
        add(RoomWire.descriptor(RoomDescriptor(entry,EntryRoomSpec(RoomSpecId("entry"),key,EntryMode.REDIRECT),RoomLifecycle.READY,null,
            AdmissionMode.OPEN,RoomCapacity(10,0,0),RedirectEndpoint("localhost",5124),setOf(RoomCapability.REDIRECT))).apply {
            addProperty("sampleSchema", 1); addProperty("sampleSequence", 1); addProperty("sampleRemainingNanos", TimeUnit.SECONDS.toNanos(5))
        })
    }
    private fun request(vararg fields: Pair<String,Any?>) = RoomWire.obj(*fields)
    private fun call(client: RoomControlClient, op: String, body: JsonObject = JsonObject(), id: String = java.util.UUID.randomUUID().toString()) = client.call(op,body,id).get(5,TimeUnit.SECONDS)
    private fun register(client: RoomControlClient, generation: Long, instance: String = "boot-$generation") = call(client,"register",request(
        "coordinator" to "coordinator", "cluster" to "main","server" to "server","instance" to instance,
        "generation" to generation,"callbackToken" to callback))
    private fun context(grant: JsonObject) = request("epoch" to grant.str("epoch"),"lease" to grant.str("lease"))
    private fun report(client: RoomControlClient, grant: JsonObject, generation: Long, sequence: Long): JsonObject {
        val reply = call(client,"report",context(grant).apply {
            addProperty("freshnessChallenge", grant.str("freshnessChallenge"))
            addProperty("instance","boot-$generation"); addProperty("generation",generation); addProperty("sequence",sequence); add("rooms",rooms())
        })
        reply.get("value")?.takeIf { it.isJsonObject }?.asJsonObject?.get("freshnessChallenge")?.let { grant.add("freshnessChallenge", it) }
        return reply
    }
    @Test fun `member fencing survives coordinator restart and stale epochs cannot report`(@TempDir dir: Path) {
        var now = 0L
        RoomControlServer(InetSocketAddress("127.0.0.1",0),callback) { RoomWire.ok() }.use { target ->
            target.start()
            val configuration = ClusterConfiguration("coordinator",cluster,"127.0.0.1",0,admin,
                listOf(ClusterMember(serverRef.server,URI("http://127.0.0.1:${target.address.port}"),memberToken)),emptyList(),emptyMap())
            val path = dir.resolve("coordinator.sqlite")
            var oldEpoch = ""
            ClusterCoordinator(configuration,DurableControlStore(path),{ now }).use { coor ->
                coor.start()
                RoomControlClient(URI("http://127.0.0.1:${coor.address.port}"),memberToken).use { client ->
                    val first = register(client,1).getAsJsonObject("value"); oldEpoch = first.str("epoch")
                    assertEquals("VALUE",report(client,first,1,0).str("status"))
                    assertEquals(0L, register(client,1).getAsJsonObject("value").get("reportSequence").asLong)
                    val second = register(client,2).getAsJsonObject("value")
                    assertEquals("NOT_AUTHORIZED",report(client,first,1,1).str("status"))
                    assertEquals("STALE_ROOM",register(client,1).str("status"))
                    assertEquals("VALUE",report(client,second,2,0).str("status"))
                    now = TimeUnit.SECONDS.toNanos(4)
                    assertEquals("VALUE",report(client,second,2,0).str("status")) // replay does not renew the lease
                    now = TimeUnit.SECONDS.toNanos(6)
                    RoomControlClient(URI("http://127.0.0.1:${coor.address.port}"),admin).use {
                        assertEquals(0,call(it,"directory").getAsJsonArray("value").size())
                    }
                }
            }
            ClusterCoordinator(configuration,DurableControlStore(path),{ now }).use { restarted ->
                restarted.start(); assertNotEquals(oldEpoch,restarted.epoch)
                RoomControlClient(URI("http://127.0.0.1:${restarted.address.port}"),memberToken).use { client ->
                    assertEquals("STALE_ROOM",register(client,1).str("status"))
                    val grant = register(client,2).getAsJsonObject("value")
                    assertEquals("VALUE",report(client,grant,2,0).str("status"))
                    assertEquals("NOT_AUTHORIZED",call(client,"report",context(grant).apply { addProperty("epoch",oldEpoch) }).str("status"))
                    assertEquals("NOT_AUTHORIZED",call(client,"register",request("coordinator" to "other","cluster" to "main","server" to "server")).str("status"))
                }
            }
        }
    }
    @Test fun `never ready remote room is absent and cannot be selected until first valid report`(@TempDir dir: Path) {
        val configuration = ClusterConfiguration("coordinator", cluster, "127.0.0.1", 0, admin,
            listOf(ClusterMember(serverRef.server, URI("http://127.0.0.1:12345"), memberToken)), emptyList(), emptyMap())
        ClusterCoordinator(configuration, DurableControlStore(dir.resolve("coordinator.sqlite"))).use { coor ->
            coor.start()
            RoomControlClient(URI("http://127.0.0.1:${coor.address.port}"), memberToken).use { client ->
                RoomControlClient(URI("http://127.0.0.1:${coor.address.port}"), admin).use { reader ->
                    val grant = register(client, 1).getAsJsonObject("value")
                    val initial = call(client, "report", context(grant).apply {
                        addProperty("freshnessChallenge", grant.str("freshnessChallenge"))
                        addProperty("instance", "boot-1"); addProperty("generation", 1); addProperty("sequence", 0)
                        add("rooms", JsonArray())
                    })
                    assertEquals("VALUE", initial.str("status"))
                    grant.add("freshnessChallenge", initial.getAsJsonObject("value").get("freshnessChallenge"))
                    assertEquals(0, call(reader, "directory").getAsJsonArray("value").size())
                    val select = context(grant).apply {
                        addProperty("cluster", "main"); addProperty("pool", "default")
                        addProperty("protocol", key.protocol); addProperty("content", key.content)
                    }
                    assertEquals("NOT_FOUND", call(client, "select", select).str("status"))
                    assertEquals("VALUE", report(client, grant, 1, 1).str("status"))
                    assertEquals(room, RoomWire.ref(call(client, "select", select).getAsJsonObject("value")))
                }
            }
        }
    }

    @Test fun `fresh heartbeats do not renew old room samples`(@TempDir dir: Path) {
        var now = 0L
        val configuration = ClusterConfiguration("coordinator",cluster,"127.0.0.1",0,admin,
            listOf(ClusterMember(serverRef.server,URI("http://127.0.0.1:12345"),memberToken)),emptyList(),emptyMap())
        ClusterCoordinator(configuration,DurableControlStore(dir.resolve("coordinator.sqlite")),{ now }).use { coor ->
            coor.start()
            RoomControlClient(URI("http://127.0.0.1:${coor.address.port}"),memberToken).use { client ->
                RoomControlClient(URI("http://127.0.0.1:${coor.address.port}"),admin).use { reader ->
                    val grant = register(client,1).getAsJsonObject("value")
                    assertEquals("VALUE",report(client,grant,1,0).str("status"))
                    assertEquals(2,call(reader,"directory").getAsJsonArray("value").size())
                    now = TimeUnit.SECONDS.toNanos(4)
                    assertEquals("VALUE",report(client,grant,1,1).str("status"))
                    now = TimeUnit.SECONDS.toNanos(5)
                    assertEquals(0,call(reader,"directory").getAsJsonArray("value").size())
                    val withdrawn = call(client,"report",context(grant).apply {
                        addProperty("freshnessChallenge",grant.str("freshnessChallenge"))
                        addProperty("instance","boot-1"); addProperty("generation",1); addProperty("sequence",2); add("rooms",JsonArray())
                    })
                    grant.add("freshnessChallenge",withdrawn.getAsJsonObject("value").get("freshnessChallenge"))
                    assertEquals("VALUE",report(client,grant,1,3).str("status"))
                    assertEquals(0,call(reader,"directory").getAsJsonArray("value").size())
                    val refreshed = rooms().apply { forEach { it.asJsonObject.addProperty("sampleSequence",2) } }
                    val response = call(client,"report",context(grant).apply {
                        addProperty("freshnessChallenge",grant.str("freshnessChallenge"))
                        addProperty("instance","boot-1"); addProperty("generation",1); addProperty("sequence",4); add("rooms",refreshed)
                    })
                    assertEquals("VALUE",response.str("status"))
                    assertEquals(2,call(reader,"directory").getAsJsonArray("value").size())
                }
            }
        }
    }

    @Test fun `reservation history does not block new reservations or replay writes after restart`(@TempDir dir: Path) {
        var reserveCalls = 0
        RoomControlServer(InetSocketAddress("127.0.0.1",0),callback) { o ->
            if (o.str("op") == "reserve") reserveCalls++
            RoomWire.ok(request("id" to "reservation","transfer" to "transfer","token" to "opaque").apply {
                add("target",RoomWire.ref(room)); add("endpoint",RoomWire.endpoint(RedirectEndpoint("localhost",5123)))
            })
        }.use { target ->
            target.start()
            val gatewayToken = "peer-gateway-test-012345678901234"
            val configuration = ClusterConfiguration("coordinator",cluster,"127.0.0.1",0,admin,
                listOf(ClusterMember(serverRef.server,URI("http://127.0.0.1:${target.address.port}"),memberToken)),
                emptyList(),mapOf(ClusterId("peer") to gatewayToken))
            val path = dir.resolve("coordinator.sqlite")
            // Fill the legacy schema to its old lifetime limit in one transaction.
            DurableControlStore(path).use { }
            java.sql.DriverManager.getConnection("jdbc:sqlite:${path.toAbsolutePath()}").use { db ->
                db.prepareStatement("""
                    WITH RECURSIVE ids(n) AS (VALUES(1) UNION ALL SELECT n+1 FROM ids WHERE n < 65536)
                    INSERT INTO control_state(kind,id,value) SELECT 'cluster-reservation','old-' || n,? FROM ids
                """.trimIndent()).use { insert ->
                    insert.setString(1, request("owner" to "server:server","fingerprint" to "0".repeat(64))
                        .apply { add("target",RoomWire.ref(room)) }.toString())
                    insert.executeUpdate()
                }
            }
            repeat(2) { boot ->
                ClusterCoordinator(configuration,DurableControlStore(path)).use { coor ->
                    coor.start()
                    RoomControlClient(URI("http://127.0.0.1:${coor.address.port}"),memberToken).use { client ->
                        val grant = register(client,1).getAsJsonObject("value"); report(client,grant,1,0)
                        val body = context(grant).apply {
                            addProperty("transfer","transfer"); add("source",RoomWire.connection(ConnectionRef(entry,ConnectionId("player"))))
                            add("target",RoomWire.ref(room)); addProperty("protocol",key.protocol); addProperty("content",key.content); addProperty("budgetMs",10000)
                        }
                        if (boot == 0) {
                            assertEquals("VALUE",client.awaitCall("reserve",body,"transfer").get(5,TimeUnit.SECONDS).str("status"))
                            assertEquals("VALUE",call(client,"reserve",body,"transfer").str("status"))
                        } else {
                            assertEquals("OUTCOME_UNKNOWN",call(client,"reserve",body,"transfer").str("status"))
                        }
                        assertEquals("OUTCOME_UNKNOWN",call(client,"reserve",body).str("status"))
                        assertEquals("KEY_CONFLICT",call(client,"reserve",body.deepCopy().apply { addProperty("content","other") }).str("status"))
                        val historical = context(grant).apply { addProperty("transfer","old-1"); add("target",RoomWire.ref(room)) }
                        for (op in listOf("lookup","cancel")) {
                            assertEquals("VALUE",client.awaitCall(op,historical,"$op-$boot").get(5,TimeUnit.SECONDS).str("status"))
                            assertEquals("NOT_AUTHORIZED",call(client,op,historical.deepCopy().apply { add("target",RoomWire.ref(entry)) }).str("status"))
                        }
                        RoomControlClient(URI("http://127.0.0.1:${coor.address.port}"),gatewayToken).use { gateway ->
                            val foreign = historical.deepCopy().apply { add("path",JsonArray().apply { add("peer") }) }
                            assertEquals("NOT_AUTHORIZED",call(gateway,"lookup",foreign).str("status"))
                        }
                        val other = body.deepCopy().apply { addProperty("transfer","spoof"); add("source",RoomWire.connection(ConnectionRef(room.copy(instance=RoomInstanceId("forged")),ConnectionId("p")))) }
                        assertEquals("NOT_AUTHORIZED",call(client,"reserve",other,"spoof").str("status"))
                    }
                }
            }
            assertEquals(1,reserveCalls)
        }
    }
    @Test fun `sqlite transfer journal and target admission fact survive independent process ownership`(@TempDir dir: Path) {
        val path = dir.resolve("state.sqlite")
        val request = TransferRequest(TransferId("persist"),ConnectionRef(entry,ConnectionId("p")),RouteRequest(JoinTarget.Room(room),key),RequestBudget(Duration.ofSeconds(30)))
        val checkpoint = TransferCheckpoint(request,TransferSnapshot(request.id,request.source,TransferState.UNKNOWN,room),true,true,1000)
        DurableControlStore(path).use { store ->
            val save = SqliteTransferJournal(store, 4096).save(checkpoint)
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3)
            while (save.poll() == null && System.nanoTime() < deadline) Thread.sleep(5)
            assertEquals(RoomResult.Value(Unit),save.poll())
            val snapshot = ReservationSnapshot(ReservationId("res"),request.id,room,ReservationState.ADMITTED,ConnectionRef(room,ConnectionId("target-player")))
            store.put("admission-fact",AdmissionArchive.key(room,request.id),AdmissionArchive.encode(snapshot))
        }
        DurableControlStore(path).use { assertEquals(listOf(checkpoint), SqliteTransferJournal(it, 4096).load()) }
        assertEquals("ADMITTED",AdmissionArchive.read(path,room,request.id)?.str("state"))
        assertNull(AdmissionArchive.read(path,room.copy(instance=RoomInstanceId("other")),request.id))
    }

    @Test fun `restart leaves room for new transfers while preserving unresolved work and terminal history`(@TempDir dir: Path) {
        val path = dir.resolve("state.sqlite")
        val route = RouteRequest(JoinTarget.Room(room), key)
        fun checkpoint(id: String, state: TransferState): TransferCheckpoint {
            val source = ConnectionRef(entry, ConnectionId(id))
            val request = TransferRequest(TransferId(id), source, route, RequestBudget(Duration.ofSeconds(30)))
            return TransferCheckpoint(request, TransferSnapshot(request.id, source, state, room),
                reserveAttempted = true, redirectAttempted = true, createdAtMillis = 1000)
        }
        val unresolved = checkpoint("unresolved", TransferState.UNKNOWN)
        val terminal = listOf(TransferState.ADMITTED, TransferState.REJECTED, TransferState.REDIRECT_SUBMITTED,
            TransferState.ABANDONED).map { checkpoint(it.name, it) }
        DurableControlStore(path).use { store ->
            for (saved in terminal + unresolved) {
                store.put("transfer", saved.request.id.value, SqliteTransferJournal.encode(saved))
            }
        }
        // Exercise reopening a database from before the recovery index existed.
        DriverManager.getConnection("jdbc:sqlite:${path.toAbsolutePath()}").use { connection ->
            connection.createStatement().use { it.execute("DROP INDEX control_unresolved_transfers") }
        }
        DurableControlStore(path).use { store ->
            val journal = SqliteTransferJournal(store, maxActive = 2)
            assertEquals(listOf(unresolved), journal.load())
            assertEquals(terminal, terminal.map { saved ->
                store.get("transfer", saved.request.id.value)?.let(SqliteTransferJournal::decode)
            })
            val live = ConnectionRef(entry, ConnectionId("new"))
            val transport = object : ConnectionTransport {
                override val capabilities = setOf(RoomCapability.REDIRECT)
                override fun connection(ref: ConnectionRef) =
                    ConnectionState(live, RoomRole.ENTRY, null).takeIf { ref == live }
            }
            val ledger = RoomAdmissionLedger(room, key, RedirectEndpoint("localhost", 5123), capacity = 4)
            val coordinator = TransferCoordinator(TargetSelector { RoomCall { null } }, ledger,
                { transport }, LobbyTransferPolicy { true }, maxRecords = 2, journal = journal)
            assertEquals(TransferState.UNKNOWN, coordinator.find(unresolved.request.id)?.state)
            val fresh = TransferRequest(TransferId("new"), live, route, RequestBudget(Duration.ofSeconds(30)))
            assertTrue(coordinator.submit(fresh) is RoomResult.Value)
        }
    }

    @Test fun `explicit gateways select the target cluster and reject loops and forged paths`(@TempDir dir: Path) {
        val aPort = java.net.ServerSocket(0).use { it.localPort }
        val bPort = java.net.ServerSocket(0).use { it.localPort }
        val other = ClusterId("other")
        val gatewayToken = "gateway-control-test-012345678901234"
        val otherRoom = room.copy(server=ServerRef(other,serverRef.server))
        val bConfig = ClusterConfiguration("other-coordinator",other,"127.0.0.1",bPort,admin,
            listOf(ClusterMember(serverRef.server,URI("http://localhost:12345"),memberToken)),emptyList(),mapOf(cluster to gatewayToken))
        val aConfig = ClusterConfiguration("coordinator",cluster,"127.0.0.1",aPort,admin,
            listOf(ClusterMember(serverRef.server,URI("http://localhost:12346"),memberToken)),
            listOf(GatewayLink(other,URI("http://127.0.0.1:$bPort"),gatewayToken)),emptyMap())
        ClusterCoordinator(bConfig,DurableControlStore(dir.resolve("b.sqlite"))).use { b ->
            b.start()
            ClusterCoordinator(aConfig,DurableControlStore(dir.resolve("a.sqlite"))).use { a ->
                a.start()
                RoomControlClient(URI("http://127.0.0.1:$bPort"),memberToken).use { memberB ->
                    val grantB = call(memberB,"register",request("coordinator" to "other-coordinator","cluster" to "other","server" to "server",
                        "instance" to "boot-1","generation" to 1,"callbackToken" to callback)).getAsJsonObject("value")
                    call(memberB,"report",context(grantB).apply {
                        addProperty("instance","boot-1"); addProperty("generation",1); addProperty("sequence",0)
                        addProperty("freshnessChallenge", grantB.str("freshnessChallenge"))
                        add("rooms",JsonArray().apply { add(RoomWire.descriptor(RoomDescriptor(otherRoom,GameRoomSpec(RoomSpecId("game"),key),
                            RoomLifecycle.READY,GamePhase.LOBBY,AdmissionMode.OPEN,RoomCapacity(1,0,0),RedirectEndpoint("localhost",5123),
                            setOf(RoomCapability.REDIRECT),setOf(PoolId("default")))).apply {
                                addProperty("sampleSchema", 1); addProperty("sampleSequence", 1); addProperty("sampleRemainingNanos", TimeUnit.SECONDS.toNanos(5))
                            }) })
                    })
                    RoomControlClient(URI("http://127.0.0.1:$aPort"),memberToken).use { memberA ->
                        val grantA = register(memberA,1).getAsJsonObject("value"); report(memberA,grantA,1,0)
                        val select = context(grantA).apply {
                            addProperty("cluster","other"); addProperty("pool","default"); addProperty("protocol",key.protocol); addProperty("content",key.content)
                        }
                        assertEquals(otherRoom,RoomWire.ref(memberA.awaitCall("select",select,"cross-cluster").get(5,TimeUnit.SECONDS).getAsJsonObject("value")))
                        assertEquals("INVALID_ARGUMENT",call(memberA,"select",select.deepCopy().apply { add("path",JsonArray().apply { add("main") }) }).str("status"))
                    }
                    RoomControlClient(URI("http://127.0.0.1:$bPort"),gatewayToken).use { gateway ->
                        val forged = request("cluster" to "other","pool" to "default","protocol" to key.protocol,"content" to key.content).apply {
                            add("path",JsonArray().apply { add("fake") })
                        }
                        assertEquals("NOT_AUTHORIZED",call(gateway,"select",forged).str("status"))
                    }
                }
            }
        }
    }
}
