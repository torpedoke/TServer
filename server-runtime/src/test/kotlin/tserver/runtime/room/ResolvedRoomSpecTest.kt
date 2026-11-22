package tserver.runtime.room

import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import tserver.api.policy.ConnectionAdmissionSelection
import tserver.api.policy.PolicyId
import tserver.api.policy.PolicySelection
import tserver.room.*

class ResolvedRoomSpecTest {
    @Test fun defaultsSnapshotAllCallerOwnedCollections() {
        val components = mutableSetOf(StandardRoomComponents.ENTRY_SERVICES)
        val gates = mutableSetOf(PolicyId("p", "ready"))
        val consume = mutableSetOf(StandardRoomCapabilities.CONNECTION)
        val authorization = RoomPluginAuthorization(consume)
        val owners = mutableMapOf("p" to authorization)
        val defaults = RoomSpecDefaults(components = components, authorizations = owners,
            policySelection = PolicySelection(startGates = gates), lobbyActionGates = gates)
        components.clear(); gates.clear(); consume.clear(); owners.clear()
        assertEquals(setOf(StandardRoomComponents.ENTRY_SERVICES), defaults.components)
        assertEquals(setOf(PolicyId("p", "ready")), defaults.policySelection.startGates)
        assertEquals(setOf(PolicyId("p", "ready")), defaults.lobbyActionGates)
        assertThrows(UnsupportedOperationException::class.java) { (defaults.lobbyActionGates as MutableSet<*>).clear() }
        assertEquals(setOf(StandardRoomCapabilities.CONNECTION), defaults.authorizations.getValue("p").consume)
        assertThrows(UnsupportedOperationException::class.java) { (defaults.components as MutableSet<*>).clear() }
        assertThrows(UnsupportedOperationException::class.java) { (authorization.consume as MutableSet<*>).clear() }
    }

    @Test fun authorizationIntersectionCannotGrantOrIncreaseQuota() {
        val requested = RoomPluginAuthorization(setOf(StandardRoomCapabilities.CONNECTION, StandardRoomCapabilities.QUESTION),
            setOf(StandardRoomCapabilities.QUESTION), budget = RoomPluginBudget(20, 200))
        val hard = RoomPluginAuthorization(setOf(StandardRoomCapabilities.CONNECTION), policyDomains = emptySet(), budget = RoomPluginBudget(2, 3))
        val resolved = requested.intersect(hard)
        assertEquals(setOf(StandardRoomCapabilities.CONNECTION), resolved.consume)
        assertTrue(resolved.provide.isEmpty())
        assertTrue(resolved.policyDomains.isEmpty())
        assertEquals(RoomPluginBudget(2, 3), resolved.budget)
    }

    @Test fun budgetIntersectionAndInvalidBounds() {
        assertEquals(RoomSpecBudgets(10, 2, 4, 3, 1), RoomSpecBudgets().intersect(RoomSpecBudgets(10, 2, 4, 3, 1)))
        assertThrows(IllegalArgumentException::class.java) { RoomSpecBudgets(connectionMaxPending = 4097) }
        assertThrows(IllegalArgumentException::class.java) { RoomSpecBudgets(maxComponents = 0) }
        assertThrows(IllegalArgumentException::class.java) { RoomPluginBudget(maxResources = 0) }
    }

    @Test fun resolvedSnapshotAndSourcesCannotBeMutatedAfterCreation() {
        val gates = mutableSetOf(PolicyId("p", "ready"))
        val origins = mutableListOf(RoomSpecSource(RoomSpecSourceKind.SPEC, "test"))
        val sourceMap = mutableMapOf("id" to origins.toList())
        val pluginOwners = mutableSetOf("p")
        val reportFields = mutableSetOf("policies.start_gates")
        val report = RoomRecommendationReport(RoomRecommendationImport("p", "base", "1", "0".repeat(64)), reportFields, emptySet())
        val spec = ResolvedRoomSpec("test", 1, 2, StandardRoomTypes.GAME, emptySet(), true, emptySet(),
            pluginOwners, emptySet(), pluginOwners, mapOf("p" to RoomPluginAuthorization()),
            PolicySelection(startGates = gates), ConnectionAdmissionSelection(gates), pluginOwners,
            mapOf("p" to ResolvedRoomPlugin("p", "1", 7)), listOf(report), sourceMap, mapOf("id" to "test"), "1".repeat(64), lobbyActionGates = gates)
        gates.clear(); origins.clear(); sourceMap.clear(); pluginOwners.clear(); reportFields.clear()
        assertEquals(setOf("p"), spec.requiredPlugins)
        assertEquals(setOf(PolicyId("p", "ready")), spec.policySelection.startGates)
        assertEquals(setOf(PolicyId("p", "ready")), spec.lobbyActionGates)
        assertTrue("native-lobby-gate-support" in spec.runtimeChecks)
        assertThrows(UnsupportedOperationException::class.java) { (spec.lobbyActionGates as MutableSet<*>).clear() }
        assertEquals(setOf(PolicyId("p", "ready")), spec.connectionAdmissionSelection.policies)
        assertEquals(1, spec.fieldSources.getValue("id").size)
        assertEquals(setOf("policies.start_gates"), spec.recommendationImports.single().appliedFields)
        assertThrows(UnsupportedOperationException::class.java) { (spec.policySelection.startGates as MutableSet<*>).clear() }
        assertThrows(UnsupportedOperationException::class.java) { (spec.fieldSources.getValue("id") as MutableList<*>).clear() }
        assertThrows(UnsupportedOperationException::class.java) { (spec.policyGrants.getValue("p") as MutableSet<*>).clear() }
        assertThrows(UnsupportedOperationException::class.java) { (spec.grants as MutableMap<*, *>).clear() }
    }
}
