package example.defaultmap

import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import tserver.api.*
import tserver.api.policy.*
import tserver.api.room.RoomViewSnapshot
import tserver.room.*
import java.nio.file.Path
import java.util.logging.Logger

/** Consumer tests compile against the SDK jar only; the fake never imports host internals. */
class DefaultMapPluginTest {
    private val target = LobbyMapSelection(LobbyMapType.CUSTOM, "中文/深蓝之海(小).tmx")
    private val other = LobbyMapSelection(LobbyMapType.CUSTOM, "other.tmx")

    @Test fun `descriptor matches the SDK generation and does not mask a stale example`() {
        val properties = java.util.Properties()
        javaClass.getResourceAsStream("/tserver-plugin.properties")!!.use { properties.load(it) }
        assertEquals(PluginApiLevel.CURRENT.toString(), properties.getProperty("api-version"))
        assertEquals("example-default-map", properties.getProperty("id"))
    }

    @Test fun `acceptance keeps start closed until receipt and subsequent map readback confirm`() {
        val h = Harness()
        assertDenied(h)
        h.observe()
        assertEquals(1, h.submissions)
        assertEquals(listOf(LobbyChange.SettingsPatch(map = target)), h.plan!!.changes)
        assertDenied(h)
        h.observe() // PENDING must not cause duplicate writes.
        assertEquals(1, h.submissions)
        h.confirm()
        assertDenied(h) // Receipt exists, but consumer has not read the next observation yet.
        h.observe()
        assertEquals(GateDecision.Allow, h.start())
    }

    @Test fun `successful initialization preserves host changes through match and return`() {
        val h = Harness()
        h.observe(); h.confirm(); h.observe()
        h.map = other
        h.observe()
        h.scope = h.scope.copy(phase = RoomPhase.IN_MATCH)
        h.observe()
        h.scope = h.scope.copy(generation = 1, phase = RoomPhase.LOBBY)
        h.observe()
        assertEquals(GateDecision.Allow, h.start())
        assertEquals(other, h.map)
        assertEquals(1, h.submissions)
        h.scope = h.scope.copy(instanceId = "different-room")
        assertDenied(h) // Readiness cannot authorize another room.
    }

    @Test fun `a new room plugin instance initializes again without retaining an old operation`() {
        val old = Harness()
        old.observe(); old.confirm(); old.observe(); old.plugin.onDisable()
        assertNull(old.listener)
        assertNull(old.startPolicy)
        val fresh = Harness()
        assertDenied(fresh)
        fresh.observe()
        assertEquals(1, fresh.submissions)
        assertDenied(fresh)
    }

    @Test fun `already selected map is confirmed from facts without writing`() {
        val h = Harness()
        h.map = target
        h.observe()
        assertEquals(0, h.submissions)
        assertEquals(GateDecision.Allow, h.start())
    }

    @Test fun `unavailable directory waits while missing and disabled maps fail closed`() {
        val waiting = Harness()
        waiting.catalog = null
        waiting.observe()
        assertEquals(0, waiting.submissions)
        assertDenied(waiting)
        waiting.catalog = waiting.availableCatalog
        waiting.observe()
        assertEquals(1, waiting.submissions)
        for (disabled in listOf(false, true)) {
            val h = Harness()
            h.catalog = if (disabled) LobbyCatalogState(listOf(LobbyMapOptionState(target, "Blue")),
                disabledMapTypes = listOf(LobbyMapType.CUSTOM)) else LobbyCatalogState(emptyList())
            h.observe()
            h.catalog = h.availableCatalog
            h.observe()
            assertEquals(0, h.submissions)
            assertDenied(h)
        }
    }

    @Test fun `missing writer or unsupported backend cannot initialize and never retries`() {
        val denied = Harness()
        denied.admission = LobbyPlanSubmission.Rejected(LobbyPlanCode.NOT_ALLOWED)
        denied.observe(); denied.observe()
        assertEquals(1, denied.submissions)
        assertDenied(denied)
        val unsupported = Harness()
        unsupported.support = emptyList()
        unsupported.observe()
        assertEquals(0, unsupported.submissions)
        assertDenied(unsupported)
    }

    @Test fun `unknown rejected partial cancelled and missing receipts never replay`() {
        for (terminal in listOf(LobbyPlanStatus.UNKNOWN, LobbyPlanStatus.REJECTED,
            LobbyPlanStatus.PARTIAL, LobbyPlanStatus.CANCELLED, null)) {
            val h = Harness()
            h.observe()
            h.result = terminal?.let { h.receipt(it, LobbyChangeStatus.UNKNOWN) }
            h.observe(); h.observe()
            assertEquals(1, h.submissions)
            assertDenied(h)
        }
    }

    @Test fun `confirmed receipt with wrong actual map cannot open start gate`() {
        val h = Harness()
        h.observe()
        h.result = h.receipt(LobbyPlanStatus.CONFIRMED, LobbyChangeStatus.CONFIRMED)
        h.observe()
        h.map = target
        h.observe()
        assertDenied(h)
        assertEquals(1, h.submissions)
    }

    @Test fun `scope changes during pending initialization never replay into new generation`() {
        val h = Harness()
        h.observe()
        h.scope = h.scope.copy(generation = 1)
        h.observe(); h.observe()
        assertEquals(1, h.submissions)
        assertDenied(h)
    }

    @Test fun `receipt scope revision and step mismatches cannot open gate`() {
        for (problem in listOf("scope", "revision", "steps")) {
            val h = Harness()
            h.observe(); h.confirm()
            h.result = when (problem) {
                "scope" -> h.receipt(LobbyPlanStatus.CONFIRMED, LobbyChangeStatus.CONFIRMED,
                    scope = h.scope.copy(instanceId = "old-room"))
                "revision" -> h.receipt(LobbyPlanStatus.CONFIRMED, LobbyChangeStatus.CONFIRMED, revision = 99)
                else -> LobbyPlanResult(h.id, h.scope, h.plan!!.expectedRevision,
                    LobbyPlanStatus.CONFIRMED, emptyList())
            }
            h.observe()
            assertDenied(h)
        }
    }

    @Test fun `submission exception is unknown and cannot trigger an automatic retry`() {
        val h = Harness()
        h.throwOnSubmit = true
        h.observe(); h.observe()
        assertEquals(1, h.submissions)
        assertDenied(h)
    }

    @Test fun `invalid configuration fails during enable before registering callbacks`() {
        for (id in listOf(null, "", "bad\nmap", "a".repeat(1025))) {
            val h = Harness(enable = false)
            assertThrows(IllegalArgumentException::class.java) { DefaultMapPlugin(id).onEnable(h) }
            assertNull(h.listener)
            assertNull(h.startPolicy)
        }
    }

    private fun assertDenied(h: Harness) = assertEquals(GateDecision.Deny(GateReason.NOT_READY), h.start())

    private inner class Harness(enable: Boolean = true) : PluginContext {
        val plugin = DefaultMapPlugin(target.id)
        var scope = MessageScope("session", "instance", 0, RoomPhase.LOBBY)
        var map = other
        val availableCatalog = LobbyCatalogState(listOf(LobbyMapOptionState(target, "深蓝之海")))
        var catalog: LobbyCatalogState? = availableCatalog
        var support = listOf(LobbyOperation.UPDATE_SETTINGS)
        var listener: RoomAutomationListener? = null
        var startPolicy: StartGatePolicy? = null
        var borrowed: AutomationSnapshot? = null
        var submissions = 0
        var plan: LobbyPlan? = null
        val id = LobbyOperationId("initial-map-operation")
        var result: LobbyPlanResult? = null
        var admission: LobbyPlanSubmission = LobbyPlanSubmission.Accepted(id)
        var throwOnSubmit = false
        override val dataDirectory: Path = Path.of("unused")
        override val logger: Logger = Logger.getLogger("default-map-example-test").apply { useParentHandlers = false }
        override val policies = object : PluginPolicies by PluginPolicies.Unsupported {
            override fun registerStartGate(name: String, policy: StartGatePolicy): Registration {
                assertEquals("map-ready", name)
                startPolicy = policy
                return Registration { startPolicy = null }
            }
        }
        override val roomAutomation = object : PluginRoomAutomation by PluginRoomAutomation.Unsupported {
            override fun subscribeChanges(listener: RoomAutomationListener): Registration {
                check(this@Harness.listener == null) { "Only one observer is allowed" }
                this@Harness.listener = listener
                return Registration { this@Harness.listener = null }
            }
            override val lobbyAutomation = object : PluginLobbyAutomation by PluginLobbyAutomation.Unsupported {
                override fun snapshot(snapshot: AutomationSnapshot): LobbyStateResult {
                    assertSame(borrowed, snapshot, "Only the original current observation is borrowed")
                    return LobbyStateResult.Available(LobbyState(scope, 7, null, emptyList(),
                        LobbySettingsState(map = map), catalog, support))
                }
                override fun submit(snapshot: AutomationSnapshot, operationKey: String, plan: LobbyPlan): LobbyPlanSubmission {
                    assertSame(borrowed, snapshot)
                    assertEquals("initial-map", operationKey)
                    submissions++
                    this@Harness.plan = plan
                    if (throwOnSubmit) throw IllegalStateException("execution outcome unknown")
                    if (admission is LobbyPlanSubmission.Accepted)
                        result = receipt(LobbyPlanStatus.PENDING, LobbyChangeStatus.PENDING)
                    return admission
                }
                override fun operation(id: LobbyOperationId): LobbyPlanLookup = result?.let { LobbyPlanLookup.Available(it) }
                    ?: LobbyPlanLookup.Rejected(LobbyPlanCode.NOT_FOUND)
            }
        }
        init { if (enable) plugin.onEnable(this) }
        fun observe() {
            val snapshot = AutomationSnapshot(scope, emptyList())
            borrowed = snapshot
            try { listener!!.observe(snapshot) } finally { borrowed = null }
        }
        fun receipt(status: LobbyPlanStatus, step: LobbyChangeStatus,
                    scope: MessageScope = this.scope, revision: Long = plan!!.expectedRevision) =
            LobbyPlanResult(id, scope, revision, status, listOf(LobbyChangeResult(0, step, step.name)))
        fun confirm() {
            map = target
            result = receipt(LobbyPlanStatus.CONFIRMED, LobbyChangeStatus.CONFIRMED)
        }
        fun start(): GateDecision = startPolicy!!.decide(StartFacts(
            RoomRef(ServerRef(ClusterId("test"), ServerId("example")), RoomInstanceId("instance")),
            scope, 1, GamePhase.LOBBY, RoomViewSnapshot(scope, 7, null, emptyList(), null, null)))
    }
}
