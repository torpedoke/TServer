package tserver.runtime.policy

import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import tserver.api.MessageScope
import tserver.api.RoomPhase
import tserver.api.policy.*
import tserver.api.room.RoomViewSnapshot
import tserver.room.*
import tserver.runtime.room.*
import java.time.*

class RoomDiagnosticsProjectionTest {
    private val room = RoomRef(ServerRef(ClusterId("cluster"), ServerId("server")), RoomInstanceId("room"))
    private val scope = MessageScope("secret-session", "secret-instance", 1, RoomPhase.IN_MATCH)
    private val selected = PolicyId("plugin", "policy")

    @Test fun controllerDiagnosticsDistinguishMissingIdleActiveAndFailure() {
        val runtime = RoomPolicyRuntime(room, PolicySelection(controller = selected))
        val missing = runtime.diagnosticProviders().single()
        assertTrue(missing.selected); assertFalse(missing.registered); assertFalse(missing.active)
        runtime.evaluateController(scope, emptyList(), null) { ControllerDecision.NoController }
        assertEquals("NOT_SELECTED", runtime.diagnosticDecisions().single().reason)
        var calls = 0
        var active = true
        var fail = false
        runtime.forOwner("idle") { true }.registerController("unused") { error("Must never run") }
        val lease = runtime.forOwner("plugin") { active }.registerController("policy") {
            calls++
            if (fail) error("secret-token-payload")
            ControllerDecision.Assign("secret-player-id")
        }
        runtime.evaluateController(scope, emptyList(), null) { ControllerDecision.NoController }
        assertEquals(1, calls)
        assertEquals("ASSIGN", runtime.diagnosticDecisions().single().decision)
        assertFalse(runtime.diagnosticDecisions().toString().contains("secret"))
        val projection = runtime.diagnosticProviders()
        assertEquals(1, calls, "Reading diagnostics cannot evaluate a policy")
        assertFalse(projection.first { it.id == "idle:unused" }.selected)
        fail = true
        runtime.evaluateController(scope, emptyList(), null) { ControllerDecision.NoController }
        assertEquals("CALLBACK_FAILED", runtime.diagnosticDecisions().single().reason)
        fail = false
        runtime.evaluateController(scope, emptyList(), null) { ControllerDecision.NoController }
        assertNull(runtime.diagnosticDecisions().single().reason)
        active = false
        assertFalse(runtime.diagnosticProviders().first { it.id == selected.toString() }.active)
        lease.close()
        assertFalse(runtime.diagnosticProviders().first { it.id == selected.toString() }.registered)
        runtime.close()
        assertTrue(runtime.diagnosticDecisions().isEmpty())
    }

    @Test fun gateReportsTheActualRejectingProvider() {
        val runtime = RoomPolicyRuntime(room, PolicySelection(startGates = setOf(selected)))
        runtime.forOwner("plugin") { true }.registerStartGate("policy") { GateDecision.Deny(GateReason.MOD_SYNC) }
        runtime.evaluateStart(scope, GamePhase.LOBBY, RoomViewSnapshot(scope, 1, null, emptyList(), null, null))
        val decision = runtime.diagnosticDecisions().single()
        assertEquals(selected.toString(), decision.provider)
        assertEquals("DENY", decision.decision)
        assertEquals("MOD_SYNC", decision.reason)
    }

    @Test fun protectionProjectionUsesMonotonicTimeAndOmitsBusinessFields() {
        var nanos = 0L
        var wall = Instant.EPOCH
        val clock = object : Clock() {
            override fun getZone() = ZoneOffset.UTC
            override fun withZone(zone: ZoneId): Clock = this
            override fun instant() = wall
        }
        val runtime = RoomPolicyRuntime(room, clock = clock, nanoTime = { nanos })
        runtime.observeScope(scope)
        runtime.forOwnerProtection("plugin") { true }.acquire(AutomaticEndProtectionRequest(scope,
            AutomaticEndProtectionKind.MATCH_DISPOSAL, "secret-reason", "secret-request", Duration.ofSeconds(10)))
        nanos = Duration.ofSeconds(3).toNanos(); wall = wall.minusSeconds(3600)
        val projection = runtime.diagnosticProtections().single()
        assertEquals(7000L, projection.remainingMillis)
        assertEquals(Instant.EPOCH.plusSeconds(10), projection.deadline)
        assertEquals("IN_MATCH:1", projection.scope)
        assertFalse(projection.toString().contains("secret"))
        nanos = Duration.ofSeconds(10).toNanos()
        assertTrue(runtime.diagnosticProtections().isEmpty())
    }

    @Test fun admissionDiagnosticsExposeCountsAndDenialWithoutIdentity() {
        val runtime = ConnectionAdmissionRuntime(room, ConnectionAdmissionSelection(setOf(selected)), true)
        runtime.attach(scope, GamePhase.LOBBY, RoomSampleQuality.FRESH, 1)
        runtime.forOwner("plugin") { true }.register("policy") { _, completion ->
            completion.complete(ConnectionAdmissionDecision.Deny(ConnectionAdmissionReason.POLICY))
        }
        runtime.submit(ConnectionAdmissionRequest("secret-request", room, stage = ConnectionAdmissionStage.RESERVE,
            identity = AdmissionIdentity(declaredName = "secret-player"), binding = "secret-token"))
        runtime.step(); runtime.step()
        val states = runtime.diagnosticStates()
        assertEquals("DENIED", states.single().state)
        assertEquals(1, states.single().count)
        val decision = runtime.diagnosticDecisions().single()
        assertEquals("plugin:policy", decision.provider)
        assertEquals("POLICY", decision.reason)
        assertFalse((states.toString() + decision).contains("secret"))
        assertTrue(runtime.diagnosticProviders().single().active)
        runtime.close()
    }
}
