package tserver.plugins.extraction.identity

import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import tserver.api.*
import tserver.api.io.*
import tserver.api.room.*
import tserver.api.schedule.ScheduledFire
import tserver.plugins.extraction.verification.RoomContext

class NodeHeartbeatTest {
    @TempDir lateinit var directory: Path
    private val host = RoomContext()
    private var time = 0L
    private val now get() = 1_800_000_000L + time
    private val app = "123e4567-e89b-12d3-a456-426614174000"
    private val config = "openPlatformUrl=http://localhost\nserverId=node\nserverSecret="+"s".repeat(40)+"\ngameAppId=$app"
    private var interval = 45.0
    private var ttl = 100
    private var mutate: (Map<String,IoValue>) -> Map<String,IoValue> = { it }
    private val calls = mutableListOf<Triple<Boolean,Int,String?>>()
    private fun start(probe: ExpansionProbe? = null, noSnapshot: Boolean = false): IdentityRuntime {
        Files.writeString(directory.resolve("uas-identity.properties"), config + if (probe != null) "\ndirectGamePort=5123" else "")
        val context = object : PluginContext by host {
            override val dataDirectory = directory
            override val roomView = if (!noSnapshot) host.views else object : PluginRoomView by host.views {
                override fun snapshot(): RoomViewResult = RoomViewResult.Rejected(RoomViewFailure.UNAVAILABLE)
            }
        }
        val platform = object : IdentityTransport by HttpIdentityTransport(IdentityConfiguration.parse(config)) {
            override fun heartbeat(available: Boolean, players: Int, expansionSha256: String?): PlatformResponse {
                calls += Triple(available,players,expansionSha256)
                return PlatformResponse(mutate(mapOf("ok" to IoValue.Bool(true), "server_id" to IoValue.Text("node"),
                    "game_app_id" to IoValue.Text(app), "expires_at" to IoValue.Number((now+ttl).toDouble()),
                    "heartbeat_interval_seconds" to IoValue.Number(interval))))
            }
            override fun publish(room: String, revision: Long, members: List<PlatformMember>) {}
        }
        return IdentityRuntime(context, (host.io.targets.currentRoom() as CallbackTargetResult.Captured).target,
            { (time - 500) * 1_000_000_000L }, { now }, transportFactory = { platform }, probeFactory = { checkNotNull(probe) }).also { it.start() }
    }
    private fun tick(second: Long) { time = second; host.schedules.callbacks.single().run(ScheduledFire(second,0,0)) }
    private fun reason(runtime: IdentityRuntime) = ((runtime.description() as IoValue.Record).values["unavailableReason"] as? IoValue.Text)?.value

    @Test fun strictWireEnvelopeAndOptionalDigest() {
        tserver.plugins.extraction.verification.HeartbeatHttpFixture().use { http ->
            val transport = HttpIdentityTransport(IdentityConfiguration.parse(config.replace("http://localhost",http.origin)))
            for (digest in listOf("a".repeat(64), "INVALID", null)) {
                transport.heartbeat(true,1,digest)
                val suffix = if (digest?.length == 64) ",\"loaded_expansion_sha256\":\"$digest\"" else ""
                assertEquals("{\"available\":true,\"current_players\":1$suffix}",http.body)
            }
            for (invalid in tserver.plugins.extraction.verification.HeartbeatHttpFixture.invalidReplies) {
                http.reply = invalid
                assertThrows(Exception::class.java) { transport.heartbeat(false,0,null) }
            }
        }
    }

    @Test fun malformedLeaseFailsClosedAndRetriesAfterSixSeconds() {
        val num = { d: Double -> IoValue.Number(d) }
        for ((key, value) in listOf("ok" to null, "ok" to IoValue.Bool(false), "server_id" to IoValue.Text("other"),
            "game_app_id" to IoValue.Text("other"), "expires_at" to num(now.toDouble()), "expires_at" to num(now+181.0),
            "heartbeat_interval_seconds" to num(0.0), "heartbeat_interval_seconds" to num(121.0), "heartbeat_interval_seconds" to num(1.5))) {
            time = 0; calls.clear(); mutate = { if (value == null) it-key else it+(key to value) }
            start().use { runtime ->
                tick(0); assertEquals("HEARTBEAT_UNAVAILABLE", reason(runtime)); tick(5); assertEquals(1, calls.size)
                mutate = { it }; tick(6); assertEquals(2, calls.size); assertNotEquals("HEARTBEAT_UNAVAILABLE", reason(runtime))
            }
            time = 0
        }
    }
    @Test fun schedulesEarlierOfIntervalAndLeaseAndIgnoresLateCompletion() {
        start(noSnapshot = true).use { runtime ->
            tick(0); assertEquals(Triple(false,0,null), calls.single()); tick(44); assertEquals(1,calls.size)
            interval=120.0; ttl=30; tick(45); tick(74); assertEquals(2,calls.size)
            host.io.hold=true; tick(75); tick(80); assertEquals(1,host.io.pending.size)
            val lost = host.io.pending.removeAt(0); host.io.hold=false; tick(81); assertEquals(3,calls.size)
            lost.first.handler.handle(IoResult.Failed(IoFailure.UNAVAILABLE)); tick(87); assertEquals(3,calls.size)
            assertNotEquals("HEARTBEAT_UNAVAILABLE",reason(runtime))
        }
    }
    @Test fun capsHumanCountAndOnlyReportsObservedScopeDigest() {
        val view=host.views.current
        val human=ConnectionView("x",null,"x",0,0,false,true,false,false,"participant")
        host.views.publish(RoomViewSnapshot(view.scope,2,null,List(257){human},null,null))
        var mode=0
        start(ExpansionProbe { _, _ -> when (mode) { 0 -> "a".repeat(64); 1 -> null; else -> error("probe") } }).use { runtime ->
            tick(0); assertEquals(Triple(true,256,"a".repeat(64)),calls.single())
            for (i in 1..2) { mode=i; host.views.publish(RoomViewSnapshot(view.scope.copy(generation=i+1L),i+2L,null,emptyList(),null,null)); tick(i.toLong())
                assertNull(calls.last().third); assertNotEquals("HEARTBEAT_UNAVAILABLE",reason(runtime)) }
            assertEquals(3,calls.size)
        }
    }

    @Test fun authenticatedConnectionRemainsVerifiedAndPublishedPastConsumeExpiry() {
        val target = MessageTarget("session", "instance", "conn-1")
        val connection = ConnectionView(target.playerId, target, "p1", 0, 0, false, true, false, false, "participant")
        host.views.publish(RoomViewSnapshot(MessageScope("session", "instance", 1, RoomPhase.LOBBY), 2, null, listOf(connection), null, null))
        Files.writeString(directory.resolve("uas-identity.properties"), config)
        val publishedMembers = mutableListOf<List<PlatformMember>>()
        val platform = object : IdentityTransport by HttpIdentityTransport(IdentityConfiguration.parse(config)) {
            override fun create(room: String, connection: String, nonce: String) = PlatformResponse(mapOf(
                "challenge_id" to IoValue.Text("a".repeat(64)),
                "observer_token" to IoValue.Text("b".repeat(64)),
                "expires_at" to IoValue.Number((now + 60).toDouble()),
            ))
            override fun consume(challenge: String, ticket: String) = PlatformResponse(mapOf(
                "account_id" to IoValue.Text("777"),
                "expires_at" to IoValue.Number((now + 30).toDouble()),
            ))
            override fun heartbeat(available: Boolean, players: Int, expansionSha256: String?) = PlatformResponse(mapOf(
                "ok" to IoValue.Bool(true), "server_id" to IoValue.Text("node"),
                "game_app_id" to IoValue.Text(app), "expires_at" to IoValue.Number((now + 180).toDouble()),
                "heartbeat_interval_seconds" to IoValue.Number(60.0),
            ))
            override fun publish(room: String, revision: Long, members: List<PlatformMember>) {
                publishedMembers += members
            }
        }
        val context = object : PluginContext by host { override val dataDirectory = directory }
        IdentityRuntime(context, (host.io.targets.currentRoom() as CallbackTargetResult.Captured).target,
            { (time - 500) * 1_000_000_000L }, { now }, transportFactory = { platform }).use { runtime ->
            runtime.start()
            tick(0)
            host.commandFixture.handlers.getValue("txjsid").execute(object : CommandCall {
                override fun argument(name: String) = if (name == "operation") "hello" else "c".repeat(32)
                override val actor = CommandActor(target.playerId, "p1", 0, 0, false, target, "participant")
                override val room = object : RoomActions { override fun requestReturnToLobby(delaySeconds: Int) = RoomReturnResult.UNAVAILABLE }
            })
            host.commandFixture.handlers.getValue("txjsid").execute(object : CommandCall {
                override fun argument(name: String) = if (name == "operation") "prove" else "d".repeat(64)
                override val actor = CommandActor(target.playerId, "p1", 0, 0, false, target, "participant")
                override val room = object : RoomActions { override fun requestReturnToLobby(delaySeconds: Int) = RoomReturnResult.UNAVAILABLE }
            })
            tick(1)
            assertEquals("VERIFIED", ((runtime.resolve(target.playerId) as IoValue.Record).values["status"] as IoValue.Text).value)
            assertEquals(1, publishedMembers.last().size)
            // Advance well past the 30s consume expires_at; heartbeat renews lease at 60s and connection stays VERIFIED.
            tick(60); tick(120)
            assertEquals("VERIFIED", ((runtime.resolve(target.playerId) as IoValue.Record).values["status"] as IoValue.Text).value)
            assertEquals(1, publishedMembers.last().size)
        }
    }
}
