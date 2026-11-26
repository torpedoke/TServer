package tserver.plugins.extraction.listing

import java.nio.file.Files
import java.nio.file.Path
import java.util.logging.*
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import tserver.api.*
import tserver.api.io.*
import tserver.api.room.RoomViewSnapshot
import tserver.api.schedule.ScheduledFire
import tserver.plugins.extraction.verification.*

class ListingHeartbeatTest {
    private val config = "openPlatformUrl=http://localhost\nroomId=room-1\nappKey=test-key\nappSecret=only-for-loopback-test"
    @Test fun configurationFailsClosedAndRedactsCredentials() {
        for (bad in listOf(config.replace("localhost","non-local"), config.replace("localhost","localhost/path"),
            config.replace("room-1","../room"),config.replace("test-key",""),config.replace("only-for-loopback-test","short"))) {
            assertThrows(IllegalArgumentException::class.java) { ListingConfiguration.parse(bad) }
        }
        val printed = ListingConfiguration.parse(config).toString()
        assertFalse(printed.contains("test-key")); assertFalse(printed.contains("only-for-loopback-test"))
    }
    @Test fun strictLoopbackRequestAndRetryHeaders() = HeartbeatHttpFixture().use { http ->
        val transport = HttpListingTransport(ListingConfiguration.parse(config.replace("http://localhost",http.origin)))
        assertEquals(ListingOutcome.Ok(null),transport.heartbeat())
        assertEquals("POST",http.method); assertEquals("/api/v1/rooms/room-1/heartbeat",http.path); assertEquals("{}",http.body)
        assertEquals("test-key",http.headers.getFirst("X-App-Key")); assertEquals("Bearer only-for-loopback-test",http.headers.getFirst("Authorization"))
        assertEquals("application/json",http.headers.getFirst("Content-Type")); assertEquals("no-store",http.headers.getFirst("Cache-Control")); assertNull(http.headers.getFirst("X-Identity-Secret"))
        for ((wire,expected) in listOf("45" to 45L, "120" to 120L,"0" to null,"121" to null,"1.5" to null,"\"45\"" to null)) {
            http.reply="""{"code":"ok","data":{"heartbeat_interval_seconds":$wire}}""".toByteArray()
            assertEquals(ListingOutcome.Ok(expected),transport.heartbeat())
        }
        for (invalid in HeartbeatHttpFixture.invalidReplies) { http.reply=invalid; assertEquals(ListingOutcome.Unavailable,transport.heartbeat()) }
        http.status=429
        for ((header,delta) in listOf("71" to 71L, "-1" to null, "2.5" to null,"Wed, 25 Nov 2026 00:00:00 GMT" to null)) {
            http.retry=header; assertEquals(ListingOutcome.HttpStatus(429,delta),transport.heartbeat())
        }
    }

    @Test fun runtimeUsesRetryTableAndIgnoresStaleScope(@TempDir directory: Path) {
        val host=RoomContext(); val logs=mutableListOf<String>()
        val context=object : PluginContext by host {
            override val dataDirectory=directory
            override val logger=Logger.getAnonymousLogger().apply { useParentHandlers=false; addHandler(object : Handler() {
                override fun publish(record: LogRecord) { logs += record.message }; override fun close() {}; override fun flush() {}
            }) }
        }
        var time=0L; var calls=0; var closed=false; var outcome: ListingOutcome=ListingOutcome.Ok(null)
        val runtime=ListingRuntime(context,(host.io.targets.currentRoom() as CallbackTargetResult.Captured).target,{ (time-500)*1_000_000_000L }) {
            object : ListingTransport { override fun heartbeat(): ListingOutcome { calls++; return outcome }; override fun close() { closed=true } }
        }
        fun tick(second: Long) { time=second; host.schedules.callbacks.single().run(ScheduledFire(second,0,0)) }
        runtime.start(); host.io.reject=true; tick(0); host.io.reject=false; tick(30) // rejected, then missing file
        Files.writeString(directory.resolve("room-listing.properties"),config); tick(59); assertEquals(0,calls); tick(60); assertEquals(1,calls)
        fun attempt(at: Long, next: ListingOutcome) { val before=calls; tick(at-1); assertEquals(before,calls); outcome=next; tick(at); assertEquals(before+1,calls) }
        attempt(90,ListingOutcome.Ok(45)); attempt(135,ListingOutcome.HttpStatus(429,7)); attempt(142,ListingOutcome.HttpStatus(429,null))
        attempt(172,ListingOutcome.HttpStatus(400,null)); var next=232L
        for (status in listOf(400,401,403,404,409)) { attempt(next,ListingOutcome.HttpStatus(status,null)); next+=60 }
        attempt(next,ListingOutcome.HttpStatus(500,null)); attempt(next+6,ListingOutcome.Unavailable); attempt(next+12,ListingOutcome.Ok(null))
        assertEquals(1,logs.count { it.endsWith("HTTP 400") }); assertEquals(1,logs.count { it.contains("120 seconds") }); assertEquals(1,logs.count { it.contains("recovered") })
        val scope=host.views.current.scope
        fun publish(s: MessageScope) = host.views.publish(RoomViewSnapshot(s,2,null,emptyList(),null,null))
        val before=calls; publish(scope.copy(generation=7,phase=RoomPhase.IN_MATCH)); assertEquals(before,calls)
        host.io.hold=true; tick(next+42); tick(next+43); assertEquals(1,host.io.pending.size)
        val stale=host.io.pending.removeAt(0); host.io.hold=false; publish(scope.copy(instanceId="new")); assertEquals(before+1,calls)
        stale.first.handler.handle(IoResult.Failed(IoFailure.UNAVAILABLE)); tick(next+49); assertEquals(before+1,calls)
        host.io.reject=true; tick(next+73); host.io.reject=false; attempt(next+79,ListingOutcome.Ok(null))
        runtime.close(); stale.first.handler.handle(IoResult.Failed(IoFailure.UNAVAILABLE)); assertTrue(closed)
        assertTrue(host.schedules.callbacks.isEmpty()); assertTrue(host.views.listeners.isEmpty()); assertTrue(host.broker.handlers.isEmpty())
    }
}
