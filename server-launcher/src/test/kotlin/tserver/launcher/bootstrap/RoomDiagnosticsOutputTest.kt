package tserver.launcher.bootstrap

import tserver.launcher.cluster.RoomControlClient
import tserver.launcher.cluster.RoomControlServer
import tserver.launcher.cluster.RoomWire
import tserver.launcher.cluster.str
import tserver.launcher.deployment.localProtocolDiagnostics
import tserver.launcher.deployment.roomDiagnosticsResponse
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import tserver.api.application.*
import tserver.room.*
import java.time.Instant

class RoomDiagnosticsOutputTest {
    @Test
    fun controlTransportPreservesExplicitDiagnosticNulls() {
        val report = RoomDiagnosticsReport(DiagnosticsAvailability.AVAILABLE, listOf(sample("instance", "entry-0")))
        val token = "diagnostics-test-control-credential"
        RoomControlServer(java.net.InetSocketAddress("127.0.0.1", 0), token,
            preserveResponseNulls = { it.str("op") == "room-diagnostics" }) {
            RoomWire.ok(roomDiagnosticsJson(report))
        }.use { server ->
            server.start()
            val uri = java.net.URI("http://127.0.0.1:" + server.address.port)
            RoomControlClient(uri, token).use { client ->
                val response = client.call("room-diagnostics").get(5, java.util.concurrent.TimeUnit.SECONDS)
                val room = response.getAsJsonObject("value").getAsJsonArray("rooms").single().asJsonObject
                assertTrue(room.getAsJsonObject("configuration").has("appliedRevision"))
                assertTrue(room.getAsJsonObject("configuration").get("appliedRevision").isJsonNull)
                assertTrue(room.get("writers").isJsonNull)
                assertTrue(room.get("automation").isJsonNull)
                val decision = room.getAsJsonArray("decisions").single().asJsonObject
                assertTrue(decision.has("provider"))
                assertTrue(decision.get("provider").isJsonNull)
                val legacy = client.call("legacy").get(5, java.util.concurrent.TimeUnit.SECONDS)
                val legacyRoom = legacy.getAsJsonObject("value").getAsJsonArray("rooms").single().asJsonObject
                assertFalse(legacyRoom.getAsJsonObject("configuration").has("appliedRevision"))
            }
        }
    }

    private fun sample(instance: String, spec: String, state: String = "OPEN") = RoomDiagnosticsSnapshot(
        RoomRef(ServerRef(ClusterId("local"), ServerId("server")), RoomInstanceId(instance)),
        state, Instant.EPOCH, 1, RoomConfigurationDiagnostic(spec, 2, null, "digest",
            if (state == "OPEN") "AWAITING_HOST_VALIDATION" else state),
        emptyList(), emptyList(),
        listOf(PolicyDecisionDiagnostic("join", null, "DENY", "UNAVAILABLE", 2, Instant.EPOCH)),
        emptyList(), emptyList(), listOf(AdmissionDiagnostic("DEFERRED", 2)))

    @Test
    fun jsonPreservesMetadataAndExplicitNulls() {
        val report = RoomDiagnosticsReport(DiagnosticsAvailability.AVAILABLE, listOf(sample("instance", "entry-0")))
        val json = roomDiagnosticsJson(report)
        assertEquals("AVAILABLE", json.get("availability").asString)
        assertEquals("LOCAL_ONLY", json.get("scope").asString)
        assertEquals("UNSUPPORTED", json.get("remoteAvailability").asString)
        assertEquals("UNSUPPORTED", json.get("isolatedWorkerAvailability").asString)
        val room = json.getAsJsonArray("rooms").single().asJsonObject
        assertEquals(Instant.EPOCH.toString(), room.get("sampledAt").asString)
        assertTrue(room.getAsJsonObject("configuration").get("appliedRevision").isJsonNull)
        val decision = room.getAsJsonArray("decisions").single().asJsonObject
        assertTrue(decision.get("provider").isJsonNull)
        assertEquals("UNAVAILABLE", decision.get("reason").asString)
        assertTrue(room.get("writers").isJsonNull, "No publication must remain distinct from disabled writers")
        assertTrue(room.get("automation").isJsonNull, "No diagnostic publication must not become zero counters")
        for (field in listOf("token", "prompt", "answer", "playerId", "stackTrace", "message"))
            assertFalse(json.has(field))
    }

    @Test
    fun jsonAndCliProjectAllWriterDomainsAndOnlyBoundedAutomationMetadata() {
        val original = sample("instance", "entry-0")
        val extended = RoomDiagnosticsSnapshot(original.room, original.state, original.sampledAt, original.sequence,
            original.configuration, original.plugins, original.providers, original.decisions, original.protections,
            original.operations, original.admission, original.presentations,
            RoomWriterDiagnostic("teams", null, "members", "moderator"),
            RoomAutomationDiagnostic(17, 2, true, 3, 4, 5, "SCOPE_EXECUTION_UNCERTAIN"))
        val report = RoomDiagnosticsReport(DiagnosticsAvailability.AVAILABLE, listOf(extended))
        val json = roomDiagnosticsJson(report)
        val room = json.getAsJsonArray("rooms").single().asJsonObject
        val writers = room.getAsJsonObject("writers")
        assertEquals(setOf("teams", "settings", "members", "moderation"), writers.keySet())
        assertEquals("teams", writers.get("teams").asString)
        assertTrue(writers.get("settings").isJsonNull)
        assertEquals("members", writers.get("members").asString)
        assertEquals("moderator", writers.get("moderation").asString)
        val automation = room.getAsJsonObject("automation")
        assertEquals(setOf("boundary", "pending", "unknownScope", "rejectedAdmissions", "rejectedExecutions", "droppedReceipts", "lastCode"), automation.keySet())
        assertEquals(17L, automation.get("boundary").asLong)
        assertEquals(2, automation.get("pending").asInt)
        assertTrue(automation.get("unknownScope").asBoolean)
        assertEquals(3L, automation.get("rejectedAdmissions").asLong)
        assertEquals(4L, automation.get("rejectedExecutions").asLong)
        assertEquals(5L, automation.get("droppedReceipts").asLong)
        assertEquals("SCOPE_EXECUTION_UNCERTAIN", automation.get("lastCode").asString)
        assertTrue(roomDiagnosticsText(report).endsWith(json.toString()), "CLI and JSON share the same explicit redacted projection")
    }

    @Test
    fun explicitlyDisabledWritersAndPublishedZeroCountersAreNotMissingPublications() {
        val original = sample("instance", "entry-0")
        val extended = RoomDiagnosticsSnapshot(original.room, original.state, original.sampledAt, original.sequence,
            original.configuration, original.plugins, original.providers, original.decisions, original.protections,
            original.operations, original.admission, original.presentations,
            RoomWriterDiagnostic(null, null, null, null), RoomAutomationDiagnostic(0, 0, false, 0, 0, 0, null))
        val report = RoomDiagnosticsReport(DiagnosticsAvailability.AVAILABLE, listOf(extended))
        val room = roomDiagnosticsJson(report).getAsJsonArray("rooms").single().asJsonObject
        assertTrue(room.get("writers").isJsonObject)
        assertTrue(room.getAsJsonObject("writers").entrySet().all { it.value.isJsonNull })
        assertEquals(0L, room.getAsJsonObject("automation").get("boundary").asLong)
        assertTrue(room.getAsJsonObject("automation").get("lastCode").isJsonNull)
    }

    @Test
    fun noLocalProtocolSupportIsUnsupportedRatherThanAnEmptySuccess() {
        assertSame(RoomDiagnosticsReport.Unsupported, localProtocolDiagnostics(false, emptyList()))
        assertEquals(DiagnosticsAvailability.AVAILABLE, localProtocolDiagnostics(true, emptyList()).availability)
        assertTrue(localProtocolDiagnostics(true, emptyList()).rooms.isEmpty())
        val closed = sample("closed-instance", "entry-0", "CLOSED")
        assertSame(closed, localProtocolDiagnostics(true, listOf(closed)).rooms.single())
        val terminal = roomDiagnosticsJson(localProtocolDiagnostics(true, listOf(closed)))
            .getAsJsonArray("rooms").single().asJsonObject
        assertEquals("CLOSED", terminal.get("state").asString)
        assertEquals("CLOSED", terminal.getAsJsonObject("configuration").get("state").asString)
        assertEquals("closed-instance", terminal.getAsJsonObject("room").get("instance").asString)
    }

    @Test
    fun managementFiltersPublishedInstancesAndRefusesUnknownOrOfficialSpecs() {
        val report = RoomDiagnosticsReport(DiagnosticsAvailability.AVAILABLE, listOf(sample("old-instance", "entry-0"), sample("other", "entry-1")))
        val backends = mapOf("entry-0" to "PROTOCOL", "entry-1" to "PROTOCOL", "game-0" to "OFFICIAL", "entry-2" to "PROTOCOL")
        val selected = roomDiagnosticsResponse(report, "entry-0", backends).getAsJsonObject("value").getAsJsonArray("rooms")
        assertEquals(1, selected.size())
        assertEquals("old-instance", selected.single().asJsonObject.getAsJsonObject("room").get("instance").asString)
        assertEquals(0, roomDiagnosticsResponse(report, "entry-2", backends).getAsJsonObject("value").getAsJsonArray("rooms").size())
        assertEquals("UNSUPPORTED", roomDiagnosticsResponse(report, "game-0", backends).get("status").asString)
        assertEquals("NOT_FOUND", roomDiagnosticsResponse(report, "missing", backends).get("status").asString)
        assertEquals(2, roomDiagnosticsResponse(report, null, backends).getAsJsonObject("value").getAsJsonArray("rooms").size())
    }
}
