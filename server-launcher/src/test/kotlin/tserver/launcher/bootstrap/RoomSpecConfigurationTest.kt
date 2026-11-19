package tserver.launcher.bootstrap

import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import tserver.api.PluginApiLevel
import tserver.api.policy.PolicyDomain
import tserver.api.policy.PolicyId
import tserver.room.*
import tserver.runtime.plugin.PluginCatalog
import tserver.runtime.room.*
import java.nio.file.Files
import java.nio.file.Path
import java.util.Properties
import java.util.jar.JarEntry
import java.util.jar.JarOutputStream

class RoomSpecConfigurationTest {
    @Test fun lobbyWritersAreExplicitRequiredSingleOwnersAndEnterEffectiveDigest() {
        jar("teams", "")
        jar("options", "")
        val catalog = PluginCatalog.scan(root)
        val empty = resolve("", catalog)
        assertNull(empty.lobbyWriters.teams)
        assertEquals("none", empty.effectiveValues["writers.teams"])
        val selected = resolve("room.spec.writers.teams=teams\nroom.spec.writers.settings=options", catalog)
        assertEquals("teams", selected.lobbyWriters.teams)
        assertEquals("options", selected.lobbyWriters.settings)
        assertTrue(selected.requiredPlugins.containsAll(setOf("teams", "options")))
        assertNotEquals(empty.effectiveDigest, selected.effectiveDigest)
        for (bad in listOf("room.spec.writers.teams=teams,options", "room.spec.writers.teams=missing",
            "room.spec.writers.teams=teams\nroom.spec.plugins.disabled=teams")) {
            assertThrows(IllegalArgumentException::class.java) { resolve(bad, catalog) }
        }
    }

    @TempDir lateinit var root: Path

    @Test fun emptyCatalogNeedsNoDirectoryAndDefaultsAreUnapplied() {
        val spec = RoomSpecConfiguration.resolve(Properties(), PluginCatalog.empty())
        assertEquals("default", spec.specId)
        assertEquals(1, spec.schema)
        assertEquals(1L, spec.desiredRevision)
        assertEquals(StandardRoomTypes.GAME, spec.roomType)
        assertTrue(spec.includeDefaults)
        assertTrue(spec.enabledPlugins.isEmpty())
        assertNull(spec.appliedRevision)
        assertEquals("ROOM_RECREATE", spec.applyMode)
        assertEquals(64, spec.effectiveDigest.length)
    }

    @Test fun parseFreezesInputAndRetainsThreeSelectionStates() {
        val properties = props("room.spec.policies.controller=@inherit\nroom.spec.policies.automatic_end=@default\nroom.spec.policies.start_gates=")
        val input = RoomSpecConfiguration.parse(properties)
        properties.setProperty("room.spec.policies.controller", "p:changed")
        assertEquals(RoomSpecValue.Inherit, input.values["policies.controller"])
        assertEquals(RoomSpecValue.Builtin, input.values["policies.automatic_end"])
        assertEquals(RoomSpecValue.Explicit(""), input.values["policies.start_gates"])
        assertThrows(UnsupportedOperationException::class.java) { (input.values as MutableMap<*, *>).clear() }
    }

    @Test fun realDescriptorRecommendationIsNotAutomaticallyImported() {
        jar("p", recommendation("p", "leader"))
        val catalog = PluginCatalog.scan(root)
        assertEquals(1, catalog.descriptors.size)
        val spec = resolve("", catalog)
        assertNull(spec.policySelection.controller)
        assertTrue(spec.recommendationImports.isEmpty())
        assertTrue(spec.requiredPlugins.isEmpty())
    }

    @Test fun explicitlyPinnedImportSelectsOwnerAndRecordsProvenance() {
        jar("p", recommendation("p", "leader"))
        val catalog = PluginCatalog.scan(root)
        val spec = resolve("room.spec.recommendations.import=${pin(catalog, "p")}", catalog)
        assertEquals(PolicyId("p", "leader"), spec.policySelection.controller)
        assertEquals(setOf("p"), spec.selectedPolicyProviders)
        assertEquals(setOf("p"), spec.requiredPlugins)
        assertEquals(RoomSpecSourceKind.RECOMMENDATION, spec.fieldSources.getValue("policies.controller").single().kind)
        assertEquals(setOf("policies.controller"), spec.recommendationImports.single().appliedFields)
    }

    @Test fun staleVersionDigestMissingImportAndDuplicateImportFail() {
        jar("p", recommendation("p", "leader"))
        val catalog = PluginCatalog.scan(root)
        val pin = pin(catalog, "p")
        for (bad in listOf(pin.replace("@1.0#", "@2.0#"), pin.substringBefore('#') + "#" + "0".repeat(64),
            "p:baseline", pin.replace(":baseline", ":missing"), "$pin,$pin")) {
            assertThrows(IllegalArgumentException::class.java) { resolve("room.spec.recommendations.import=$bad", catalog) }
        }
    }

    @Test fun precedenceAndExplicitBuiltinOverrideImportedDefault() {
        jar("p", "room.policy.providers.controller=p:imported,p:server,p:template,p:spec\nroom.recommendations=baseline\nroom.recommendation.baseline.policies.controller=p:imported")
        val catalog = PluginCatalog.scan(root)
        fun resolve(value: String) = RoomSpecConfiguration.resolve(props("room.spec.recommendations.import=${pin(catalog, "p")}\n$value"), catalog,
            serverDefaults = props("room.spec.policies.controller=p:server"), template = props("room.spec.policies.controller=p:template"))
        assertEquals(PolicyId("p", "template"), resolve("").policySelection.controller)
        assertEquals(PolicyId("p", "spec"), resolve("room.spec.policies.controller=p:spec").policySelection.controller)
        assertEquals(PolicyId("p", "template"), resolve("room.spec.policies.controller=@inherit").policySelection.controller)
        val reset = resolve("room.spec.policies.controller=@default")
        assertNull(reset.policySelection.controller)
        assertEquals(setOf("policies.controller"), reset.recommendationImports.single().overriddenFields)
    }

    @Test fun conflictingSingleRecommendationsRequireHigherExplicitValue() {
        jar("p", recommendation("p", "leader")); jar("q", recommendation("q", "leader"))
        val catalog = PluginCatalog.scan(root)
        val imports = "room.spec.recommendations.import=${pin(catalog, "p")},${pin(catalog, "q")}"
        assertThrows(IllegalArgumentException::class.java) { resolve(imports, catalog) }
        assertThrows(IllegalArgumentException::class.java) { resolve("$imports\nroom.spec.policies.controller=@inherit", catalog) }
        assertNull(resolve("$imports\nroom.spec.policies.controller=@default", catalog).policySelection.controller)
        assertEquals(PolicyId("q", "leader"), resolve("$imports\nroom.spec.policies.controller=q:leader", catalog).policySelection.controller)
    }

    @Test fun gateRecommendationsDoNotUnionAndExplicitEmptyClears() {
        for (owner in listOf("p", "q")) jar(owner, "room.policy.providers.start_gates=$owner:ready\nroom.recommendations=baseline\nroom.recommendation.baseline.policies.start_gates=$owner:ready")
        val catalog = PluginCatalog.scan(root)
        val imports = "room.spec.recommendations.import=${pin(catalog, "p")},${pin(catalog, "q")}"
        assertThrows(IllegalArgumentException::class.java) { resolve(imports, catalog) }
        assertTrue(resolve("$imports\nroom.spec.policies.start_gates=", catalog).policySelection.startGates.isEmpty())
        val selected = resolve("$imports\nroom.spec.policies.start_gates=q:ready", catalog)
        assertEquals(setOf(PolicyId("q", "ready")), selected.policySelection.startGates)
    }

    @Test fun identicalRecommendationValuesKeepAllSources() {
        jar("p", "room.recommendations=first,second\nroom.recommendation.first.include_defaults=false\nroom.recommendation.second.include_defaults=false")
        val catalog = PluginCatalog.scan(root)
        val spec = resolve("room.spec.recommendations.import=${pin(catalog, "p", "first")},${pin(catalog, "p", "second")}", catalog)
        assertFalse(spec.includeDefaults)
        assertEquals(2, spec.fieldSources.getValue("include_defaults").size)
        assertTrue(spec.recommendationImports.all { "include_defaults" in it.appliedFields })
    }

    @Test fun oldEmptyPoliciesBlockRecommendationsAndNewKeysSupersedeLegacyAliases() {
        jar("p", recommendation("p", "leader"))
        val catalog = PluginCatalog.scan(root)
        val imports = "room.spec.recommendations.import=${pin(catalog, "p")}"
        assertNull(resolve("$imports\nroom.policies.controller=", catalog).policySelection.controller)
        assertEquals(PolicyId("p", "leader"), resolve("room.policies.controller=\nroom.spec.policies.controller=p:leader", catalog).policySelection.controller)
        assertTrue(resolve("room.policies.start_gates=", catalog).policySelection.startGates.isEmpty())
        assertEquals(PolicyId("p", "leader"), resolve("room.policy.controller=p:leader", catalog).policySelection.controller)
    }

    @Test fun oldGlobalRequiredSeparatesApplicationAndRoomLifecycle() {
        jar("p"); jar("web", "lifecycle=application")
        val catalog = PluginCatalog.scan(root)
        val resolved = resolve("plugins.required=p,web", catalog)
        assertEquals(setOf("p"), resolved.requiredPlugins)
        assertEquals(setOf("p"), resolved.enabledPlugins)
        assertThrows(IllegalArgumentException::class.java) { resolve("room.spec.plugins.required=web", catalog) }
        assertThrows(IllegalArgumentException::class.java) { resolve("plugins.required=missing", catalog) }
        assertEquals(setOf("p"), RoomSpecConfiguration.resolve(Properties(), catalog,
            RoomSpecDefaults(requiredPlugins = setOf("p", "web"))).requiredPlugins)
    }

    @Test fun disabledNamesFilteredByCatalogRemainLegal() {
        jar("p"); jar("disabled")
        val catalog = PluginCatalog.scan(root, disabled = setOf("disabled"))
        val resolved = resolve("plugins.disabled=disabled,uninstalled", catalog)
        assertEquals(setOf("p"), resolved.enabledPlugins)
        assertEquals(setOf("disabled", "uninstalled"), resolved.disabledPlugins)
        assertThrows(IllegalArgumentException::class.java) { resolve("plugins.disabled=disabled\nplugins.required=disabled", catalog) }
    }

    @Test fun listReplacementAndRequiredDisabledFailures() {
        jar("p"); jar("q")
        val catalog = PluginCatalog.scan(root)
        val spec = RoomSpecConfiguration.resolve(props("room.spec.plugins.enabled=q"), catalog,
            serverDefaults = props("room.spec.plugins.enabled=p"))
        assertEquals(setOf("q"), spec.enabledPlugins)
        assertTrue(resolve("room.spec.plugins.enabled=", catalog).enabledPlugins.isEmpty())
        for (config in listOf("room.spec.plugins.required=missing", "room.spec.plugins.disabled=p\nroom.spec.plugins.required=p",
            "room.spec.plugins.enabled=q\nroom.spec.policies.controller=p:leader", "room.spec.plugins.enabled=unknown")) {
            assertThrows(IllegalArgumentException::class.java) { resolve(config, catalog) }
        }
    }

    @Test fun componentOwnershipAndUnknownDeclarationsFailBeforeClassLoading() {
        jar("p", "room-components=true\nroom.components.ids=p.flow")
        val catalog = PluginCatalog.scan(root)
        val spec = resolve("room.spec.components=p.flow\nroom.spec.excluded_defaults=core.entry.protocol\nroom.spec.include_defaults=false", catalog)
        assertEquals(setOf(RoomComponentId("p.flow")), spec.components)
        assertEquals(setOf("p"), spec.requiredPlugins)
        assertFalse(spec.includeDefaults)
        for (bad in listOf("room.spec.components=missing.flow", "room.spec.components=p.unknown", "room.spec.components=core.missing",
            "room.spec.components=p.flow\nroom.spec.plugins.disabled=p", "room.spec.components=p.flow\nroom.spec.excluded_defaults=p.flow")) {
            assertThrows(IllegalArgumentException::class.java) { resolve(bad, catalog) }
        }
    }

    @Test fun protocolDefaultComponentsAndUnsupportedConnectionSelection() {
        jar("p")
        val catalog = PluginCatalog.scan(root)
        val defaults = RoomSpecDefaults(roomType = StandardRoomTypes.ENTRY,
            components = setOf(StandardRoomComponents.ENTRY_SERVICES), connectionAdmissionSupported = false)
        val spec = RoomSpecConfiguration.resolve(Properties(), catalog, defaults)
        assertEquals(StandardRoomTypes.ENTRY, spec.roomType)
        assertEquals(setOf(StandardRoomComponents.ENTRY_SERVICES), spec.components)
        assertThrows(IllegalArgumentException::class.java) {
            RoomSpecConfiguration.resolve(props("room.spec.policies.connection_admission=p:check"), catalog, defaults)
        }
    }

    @Test fun descriptorPolicyNamesAndDomainsAreValidatedBeforeEnable() {
        jar("p", "room.policy.providers.controller=p:leader")
        val catalog = PluginCatalog.scan(root)
        for (bad in listOf("room.spec.policies.controller=p:unknown", "room.spec.policies.start_gates=p:leader")) {
            assertThrows(IllegalArgumentException::class.java) { resolve(bad, catalog) }
        }
        assertEquals(PolicyId("p", "leader"), resolve("room.spec.policies.controller=p:leader", catalog).policySelection.controller)
    }

    @Test fun recommendedSelectionDoesNotGrantItselfPolicyPermission() {
        jar("p", recommendation("p", "leader"))
        val catalog = PluginCatalog.scan(root)
        assertThrows(IllegalArgumentException::class.java) {
            resolve("room.spec.recommendations.import=${pin(catalog, "p")}\nroom.spec.grants.p.policy_domains=", catalog)
        }
    }

    @Test fun domainRestrictionsIncludeIndependentRequestPermission() {
        jar("p")
        val catalog = PluginCatalog.scan(root)
        val spec = resolve("room.spec.grants.p.policy_domains=controller,connection_admission", catalog)
        assertEquals(setOf(PolicyDomain.CONTROLLER), spec.policyGrants.getValue("p"))
        assertEquals(setOf("p"), spec.connectionAdmissionGrants)
        assertThrows(IllegalArgumentException::class.java) { resolve("room.spec.grants.p.policy_domains=controller\nroom.spec.policies.connection_admission=p:check", catalog) }
    }

    @Test fun hostAndLowerLayerPermissionsCannotBeExpanded() {
        jar("p", "room-components=true")
        val catalog = PluginCatalog.scan(root)
        val hard = RoomPluginAuthorization(consume = setOf(StandardRoomCapabilities.CONNECTION),
            policyDomains = setOf(RoomSpecPolicyDomain.CONTROLLER), budget = RoomPluginBudget(2, 4))
        val spec = RoomSpecConfiguration.resolve(props("room.spec.grants.p.consume=core.connection@1,core.question@1\nroom.spec.grants.p.provide=core.question@1\nroom.spec.grants.p.budget.max_resources=20"),
            catalog, RoomSpecDefaults(hardLimits = mapOf("p" to hard)))
        assertEquals(setOf(StandardRoomCapabilities.CONNECTION), spec.grants.getValue("p").consume)
        assertTrue(spec.grants.getValue("p").provide.isEmpty())
        assertEquals(4, spec.budgets.getValue("p").maxResources)
        assertEquals(RoomSpecSourceKind.HOST_LIMIT, spec.fieldSources.getValue("grants.p.consume").last().kind)
        assertThrows(IllegalArgumentException::class.java) {
            RoomSpecConfiguration.resolve(props("room.spec.grants.p.policy_domains=controller,start_gates\nroom.spec.policies.start_gates=p:ready"), catalog,
                serverDefaults = props("room.spec.grants.p.policy_domains=controller"))
        }
    }

    @Test fun requiredCapabilityCannotSurviveGrantIntersectionFailure() {
        jar("p", "room-capabilities.required=core.connection@1")
        val catalog = PluginCatalog.scan(root)
        assertEquals(1, catalog.descriptors.size)
        assertThrows(IllegalArgumentException::class.java) { resolve("", catalog) }
        assertEquals(setOf(StandardRoomCapabilities.CONNECTION), resolve("room.spec.grants.p.consume=core.connection@1", catalog).grants.getValue("p").consume)
    }

    @Test fun budgetCeilingsApplyAndUnsupportedBudgetsFail() {
        jar("p")
        val catalog = PluginCatalog.scan(root)
        val spec = RoomSpecConfiguration.resolve(props("room.spec.budgets.max_components=900\nroom.spec.budgets.max_resources_per_plugin=50\nroom.spec.grants.p.budget.max_resources=200"), catalog,
            serverDefaults = props("room.spec.budgets.max_resources_per_plugin=7"))
        assertEquals(256, spec.limits.maxComponents)
        assertEquals(7, spec.limits.maxResourcesPerPlugin)
        assertEquals(7, spec.budgets.getValue("p").maxResources)
        for (key in listOf("budgets.max_io_tasks", "grants.p.budget.max_io_bytes", "room_ref", "port", "directory", "budgets.connection_max_pending")) {
            val value = if (key == "budgets.connection_max_pending") "0" else "1"
            assertThrows(IllegalArgumentException::class.java) { resolve("room.spec.$key=$value", catalog) }
        }
    }

    @Test fun exactPluginVersionAndSchemaAreChecked() {
        jar("p")
        val catalog = PluginCatalog.scan(root)
        assertEquals("1.0", resolve("room.spec.plugins.versions.p=1.0", catalog).plugins.getValue("p").version)
        for (bad in listOf("room.spec.plugins.versions.p=2.0", "room.spec.plugins.versions.unknown=1.0", "room.spec.schema=2", "room.spec.desired_revision=-1")) {
            assertThrows(IllegalArgumentException::class.java) { resolve(bad, catalog) }
        }
    }

    @Test fun effectiveDigestIsOrderIndependentAndTracksRevisionAndPluginVersion() {
        jar("p"); jar("q")
        val catalog = PluginCatalog.scan(root)
        val a = resolve("room.spec.plugins.enabled=p,q\nroom.spec.policies.start_gates=p:a,q:b", catalog)
        val b = resolve("room.spec.policies.start_gates=q:b,p:a\nroom.spec.plugins.enabled=q,p", catalog)
        assertEquals(a.effectiveDigest, b.effectiveDigest)
        assertNotEquals(a.effectiveDigest, resolve("room.spec.plugins.enabled=p,q\nroom.spec.policies.start_gates=p:a,q:b\nroom.spec.desired_revision=2", catalog).effectiveDigest)
        assertTrue(a.effectiveValues.keys.all { it in a.fieldSources })
        assertThrows(UnsupportedOperationException::class.java) { (a.policySelection.startGates as MutableSet<*>).clear() }
        assertThrows(UnsupportedOperationException::class.java) { (a.fieldSources as MutableMap<*, *>).clear() }
        assertThrows(UnsupportedOperationException::class.java) { (a.fieldSources.getValue("id") as MutableList<*>).clear() }
        assertThrows(UnsupportedOperationException::class.java) { (a.authorizations as MutableMap<*, *>).clear() }
    }

    @Test fun invalidListsAndUnknownGrantsFailClosed() {
        jar("p")
        val catalog = PluginCatalog.scan(root)
        for (bad in listOf("room.spec.components=core.entry.flow,", "room.spec.plugins.enabled=p,p", "room.spec.policies.start_gates=p:a,p:a",
            "room.spec.grants.unknown.consume=core.connection@1", "room.spec.grants.p.policy_domains=made_up",
            "room.spec.grants.p.consume=core.connection@1,core.connection@2")) {
            assertThrows(IllegalArgumentException::class.java) { resolve(bad, catalog) }
        }
    }

    @Test fun globalRequiredCannotBeClearedByRoomOverride() {
        jar("p")
        val catalog = PluginCatalog.scan(root)
        assertEquals(setOf("p"), resolve("plugins.required=p\nroom.spec.plugins.required=", catalog).requiredPlugins)
        assertThrows(IllegalArgumentException::class.java) {
            resolve("plugins.required=p\nroom.spec.plugins.enabled=\nroom.spec.plugins.required=", catalog)
        }
    }

    @Test fun explicitDefaultClearsVersionPinAndUnknownGrantResetStillFails() {
        jar("p")
        val catalog = PluginCatalog.scan(root)
        val resolved = RoomSpecConfiguration.resolve(props("room.spec.plugins.versions.p=@default"), catalog,
            serverDefaults = props("room.spec.plugins.versions.p=2.0"))
        assertFalse("plugins.versions.p" in resolved.effectiveValues)
        assertThrows(IllegalArgumentException::class.java) { resolve("room.spec.grants.unknown.policy_domains=@default", catalog) }
    }

    @Test fun explicitLowerCapabilityAndBudgetCeilingsCannotBeExpandedByTemplate() {
        jar("p")
        val catalog = PluginCatalog.scan(root)
        val resolved = RoomSpecConfiguration.resolve(props("room.spec.grants.p.consume=core.connection@1,core.question@1\nroom.spec.grants.p.budget.max_resources=20"), catalog,
            serverDefaults = props("room.spec.grants.p.consume=core.connection@1\nroom.spec.grants.p.budget.max_resources=3"))
        assertEquals(setOf(StandardRoomCapabilities.CONNECTION), resolved.grants.getValue("p").consume)
        assertEquals(3, resolved.budgets.getValue("p").maxResources)
        assertTrue(resolved.fieldSources.getValue("grants.p.consume").any { it.kind == RoomSpecSourceKind.SERVER })
    }

    @Test fun disabledOwnersRetainDormantGrantSourcesButReceiveNoAuthority() {
        jar("p", "room-components=true\nroom-capabilities.required=core.connection@1")
        jar("q")
        val input = props("plugins.disabled=p\nroom.spec.grants.p.consume=core.connection@1\n" +
            "room.spec.grants.p.provide=core.question@1\nroom.spec.grants.p.policy_domains=controller,connection_admission\n" +
            "room.spec.grants.p.budget.max_components=2\nroom.spec.grants.p.budget.max_resources=3")
        for (filtered in listOf(false, true)) {
            val catalog = PluginCatalog.scan(root, disabled = if (filtered) setOf("p") else emptySet())
            val resolved = RoomSpecConfiguration.resolve(input, catalog)
            assertEquals(setOf("q"), resolved.enabledPlugins)
            assertFalse("p" in resolved.authorizations)
            assertFalse("p" in resolved.grants)
            assertFalse("p" in resolved.policyDomains)
            assertFalse("p" in resolved.policyGrants)
            assertFalse("p" in resolved.connectionAdmissionGrants)
            assertFalse("p" in resolved.budgets)
            assertEquals("core.connection@1", resolved.effectiveValues["grants.p.consume"])
            assertEquals("3", resolved.effectiveValues["grants.p.budget.max_resources"])
            assertEquals(RoomSpecSourceKind.SPEC, resolved.fieldSources.getValue("grants.p.consume").single().kind)
            assertEquals(resolved.effectiveDigest, RoomSpecConfiguration.resolve(input, catalog).effectiveDigest)
            assertThrows(UnsupportedOperationException::class.java) { (resolved.fieldSources.getValue("grants.p.consume") as MutableList<*>).clear() }
        }
        val reenabled = Properties().apply { putAll(input); remove("plugins.disabled") }
        val active = RoomSpecConfiguration.resolve(reenabled, PluginCatalog.scan(root))
        assertTrue("p" in active.authorizations)
        assertEquals(setOf(StandardRoomCapabilities.CONNECTION), active.grants.getValue("p").consume)
        val malformed = Properties().apply { putAll(input); setProperty("room.spec.grants.p.policy_domains", "unknown") }
        assertThrows(IllegalArgumentException::class.java) { RoomSpecConfiguration.resolve(malformed, PluginCatalog.empty()) }
    }

    @Test fun importedRecommendationBuiltinControlResolvesToInternalDefault() {
        jar("p", "room.recommendations=reset\nroom.recommendation.reset.policies.controller=@default")
        val catalog = PluginCatalog.scan(root)
        val resolved = RoomSpecConfiguration.resolve(props("room.spec.recommendations.import=${pin(catalog, "p", "reset")}"), catalog,
            RoomSpecDefaults(policySelection = tserver.api.policy.PolicySelection(controller = PolicyId("p", "leader"))))
        assertNull(resolved.policySelection.controller)
        assertEquals("default", resolved.effectiveValues["policies.controller"])
        assertTrue(resolved.selectedPolicyProviders.isEmpty())
        assertEquals(setOf("policies.controller"), resolved.recommendationImports.single().appliedFields)
    }

    @Test fun disabledOwnersRetainLowerLayerConfigurationAndStillRejectDependencies() {
        jar("p", "room-components=true\nroom.components.ids=p.flow\nroom.policy.providers.controller=p:leader")
        val dormant = "plugins.disabled=p\nroom.spec.grants.p.consume=core.connection@1"
        for (filtered in listOf(false, true)) {
            val catalog = PluginCatalog.scan(root, disabled = if (filtered) setOf("p") else emptySet())
            for (dependency in listOf("plugins.required=p", "room.spec.plugins.required=p", "room.spec.components=p.flow",
                "room.spec.policies.controller=p:leader", "room.spec.policies.connection_admission=p:check")) {
                assertThrows(IllegalArgumentException::class.java) { resolve("$dormant\n$dependency", catalog) }
            }
        }
        val catalog = PluginCatalog.scan(root, disabled = setOf("p"))
        val resolved = RoomSpecConfiguration.resolve(props("room.spec.plugins.disabled=p"), catalog,
            serverDefaults = props("room.spec.grants.p.consume=core.connection@1"))
        assertTrue(resolved.authorizations.isEmpty())
        assertEquals(RoomSpecSourceKind.SERVER, resolved.fieldSources.getValue("grants.p.consume").single().kind)
        assertThrows(IllegalArgumentException::class.java) { resolve("room.spec.grants.unknown.consume=core.connection@1", catalog) }
    }

    @Test fun legacyPluginListsPreserveEmptyFilteringAndDeduplicationThroughServerLoad() {
        jar("p"); jar("q")
        val home = root.resolve("home")
        Files.createDirectories(home.resolve("config"))
        val file = home.resolve("config/server.properties")
        Files.writeString(file, "plugins.required=,p,p, ,\nplugins.disabled=q,,q,\n", Charsets.UTF_8)
        val configuration = ServerConfiguration.load(home)
        assertEquals(setOf("p"), configuration.requiredPlugins)
        assertEquals(setOf("q"), configuration.disabledPlugins)
        val catalog = PluginCatalog.scan(root, disabled = configuration.disabledPlugins)
        val resolved = RoomSpecConfiguration.resolve(configuration.roomSpecInput, catalog)
        assertEquals(setOf("p"), resolved.requiredPlugins)
        assertEquals(setOf("q"), resolved.disabledPlugins)
        Files.writeString(file, "plugins.required=, ,\nplugins.disabled=,,\n", Charsets.UTF_8)
        val empty = ServerConfiguration.load(home)
        assertTrue(empty.requiredPlugins.isEmpty())
        assertTrue(empty.disabledPlugins.isEmpty())
        assertTrue(RoomSpecConfiguration.resolve(empty.roomSpecInput, PluginCatalog.empty()).requiredPlugins.isEmpty())
        for (bad in listOf("room.spec.plugins.required=p,p", "room.spec.plugins.disabled=p,", "room.spec.plugins.required=,")) {
            assertThrows(IllegalArgumentException::class.java) { resolve(bad, catalog) }
        }
    }

    @Test fun literalControlWordsRemainPluginIdsInOldAndNewLists() {
        jar("default"); jar("inherit"); jar("other")
        val catalog = PluginCatalog.scan(root)
        assertEquals(setOf("default"), resolve("room.spec.plugins.enabled=default", catalog).enabledPlugins)
        assertEquals(setOf("inherit"), resolve("room.spec.plugins.enabled=inherit", catalog).enabledPlugins)
        assertEquals(setOf("inherit"), resolve("room.spec.plugins.required=inherit", catalog).requiredPlugins)
        assertEquals(setOf("default", "inherit"), resolve("plugins.required=default,inherit,default,,", catalog).requiredPlugins)
        for (id in listOf("default", "inherit")) {
            assertEquals(setOf(id), resolve("plugins.disabled=$id", catalog).disabledPlugins)
            assertFalse(id in resolve("plugins.disabled=$id", catalog).enabledPlugins)
            assertEquals(setOf(id), resolve("room.spec.plugins.disabled=$id", catalog).disabledPlugins)
        }
        assertEquals(setOf("other"), resolve("plugins.disabled=default,inherit,default,,", catalog).enabledPlugins)
    }

    @Test fun newControlTokensAreUnambiguousAcrossFieldsAndVersionDefaultIsLiteral() {
        jar("p", version = "default"); jar("q")
        val catalog = PluginCatalog.scan(root)
        val server = props("room.spec.plugins.enabled=p\nroom.spec.plugins.versions.p=default")
        assertEquals(setOf("p"), RoomSpecConfiguration.resolve(props("room.spec.plugins.enabled=@inherit"), catalog,
            serverDefaults = server).enabledPlugins)
        assertEquals(setOf("p", "q"), RoomSpecConfiguration.resolve(props("room.spec.plugins.enabled=@default"), catalog,
            serverDefaults = server).enabledPlugins)
        val pinned = resolve("room.spec.plugins.versions.p=default", catalog)
        assertEquals("default", pinned.effectiveValues["plugins.versions.p"])
        assertEquals("default", pinned.plugins.getValue("p").version)
        val reset = RoomSpecConfiguration.resolve(props("room.spec.plugins.versions.p=@default"), catalog,
            serverDefaults = props("room.spec.plugins.versions.p=not-installed"))
        assertFalse("plugins.versions.p" in reset.effectiveValues)
        assertNotEquals(pinned.effectiveDigest, reset.effectiveDigest)
        assertEquals("inherit", resolve("room.spec.id=inherit", catalog).specId)
        assertEquals("default", resolve("room.spec.id=default", catalog).specId)
        for (literal in listOf("default", "inherit", "")) {
            assertThrows(IllegalArgumentException::class.java) { resolve("room.spec.policies.controller=$literal", catalog) }
        }
        assertNull(resolve("room.spec.policies.controller=@default", catalog).policySelection.controller)
        assertNull(resolve("room.policies.controller=", catalog).policySelection.controller)
        for (control in listOf("@default", "@inherit")) {
            assertThrows(IllegalArgumentException::class.java) { resolve("plugins.disabled=$control", catalog) }
            assertThrows(IllegalArgumentException::class.java) { resolve("plugins.required=$control", catalog) }
        }
    }

    @Test fun explicitEmptyComponentDeclarationCannotUseLegacyDiscoveryFallback() {
        jar("p", "room-components=true")
        val legacy = PluginCatalog.scan(root)
        assertFalse(legacy.descriptors.single().roomSpecMetadata.hasComponentDeclaration)
        assertEquals(setOf(RoomComponentId("p.hidden")), resolve("room.spec.components=p.hidden", legacy).components)
        jar("p", "room-components=true\nroom.components.ids=")
        val empty = PluginCatalog.scan(root)
        assertTrue(empty.descriptors.single().roomSpecMetadata.hasComponentDeclaration)
        for (field in listOf("components", "excluded_defaults")) {
            assertThrows(IllegalArgumentException::class.java) { resolve("room.spec.$field=p.hidden", empty) }
        }
        jar("p", "room-components=true\nroom.components.ids=p.flow")
        val declared = PluginCatalog.scan(root)
        assertEquals(setOf(RoomComponentId("p.flow")), resolve("room.spec.components=p.flow", declared).components)
        assertThrows(IllegalArgumentException::class.java) { resolve("room.spec.components=p.hidden", declared) }
    }

    @Test fun rejectedCoreOwnerCannotSatisfyRequiredOrSelectedProviders() {
        jar("core", "room.policy.providers.controller=core:leader")
        val catalog = PluginCatalog.scan(root)
        assertTrue(catalog.descriptors.isEmpty())
        for (configuration in listOf("plugins.required=core", "room.spec.plugins.required=core", "room.spec.policies.controller=core:leader")) {
            assertThrows(IllegalArgumentException::class.java) { resolve(configuration, catalog) }
        }
    }

    @Test fun presentationSelectionRequiresExplicitGrantAndBecomesRequired() {
        jar("p", "room.presentation.providers.welcome=p:welcome")
        val catalog = PluginCatalog.scan(root)
        assertThrows(IllegalArgumentException::class.java) { resolve("room.spec.presentations.welcome=p:welcome", catalog) }
        val spec = resolve("""
            room.spec.presentations.welcome=p:welcome
            room.spec.grants.p.presentation_slots=welcome
        """.trimIndent(), catalog)
        assertEquals(tserver.api.presentation.PresentationId("p", "welcome"), spec.presentationSelection.welcome)
        assertEquals(setOf("p"), spec.requiredPlugins)
        assertEquals(setOf(tserver.api.presentation.PresentationSlot.WELCOME), spec.presentationGrants.getValue("p"))
        assertTrue("presentation-registrations" in spec.runtimeChecks)
    }

    @Test fun presentationInheritanceBuiltinEmptyAndDisabledProviderRemainDistinct() {
        jar("p", "room.presentation.providers.welcome=p:welcome")
        val catalog = PluginCatalog.scan(root)
        val server = props("""
            room.spec.presentations.welcome=p:welcome
            room.spec.grants.p.presentation_slots=welcome
        """.trimIndent())
        fun resolved(value: String) = RoomSpecConfiguration.resolve(props(value), catalog, serverDefaults = server)
        assertNotNull(resolved("room.spec.presentations.welcome=@inherit").presentationSelection.welcome)
        assertNull(resolved("room.spec.presentations.welcome=@default").presentationSelection.welcome)
        for (config in listOf("room.spec.presentations.welcome=", "room.spec.plugins.disabled=p", "room.spec.grants.p.presentation_slots="))
            assertThrows(IllegalArgumentException::class.java) { resolved(config) }
        assertThrows(IllegalArgumentException::class.java) { resolve("room.spec.presentations.unknown=p:welcome", catalog) }
    }

    @Test fun presentationRecommendationIsExplicitAndCannotGrantItselfAuthority() {
        jar("p", """
            room.presentation.providers.welcome=p:welcome
            room.recommendations=baseline
            room.recommendation.baseline.presentations.welcome=p:welcome
        """.trimIndent())
        val catalog = PluginCatalog.scan(root)
        assertNull(resolve("", catalog).presentationSelection.welcome)
        assertThrows(IllegalArgumentException::class.java) { resolve("room.spec.recommendations.import=${pin(catalog, "p")}", catalog) }
        val spec = resolve("""
            room.spec.recommendations.import=${pin(catalog, "p")}
            room.spec.grants.p.presentation_slots=welcome
        """.trimIndent(), catalog)
        assertNotNull(spec.presentationSelection.welcome)
        assertEquals(setOf("presentations.welcome"), spec.recommendationImports.single().appliedFields)
    }

    @Test fun presentationGrantCannotEnlargeAnExplicitLowerLayerCeiling() {
        jar("p", "room.presentation.providers.welcome=p:welcome")
        val catalog = PluginCatalog.scan(root)
        assertThrows(IllegalArgumentException::class.java) {
            RoomSpecConfiguration.resolve(props("""
                room.spec.presentations.welcome=p:welcome
                room.spec.grants.p.presentation_slots=welcome,return_to_lobby
            """.trimIndent()), catalog, serverDefaults = props("room.spec.grants.p.presentation_slots=return_to_lobby"))
        }
    }

    @Test fun membersAndModerationWritersDefaultToNoneAndRetainSourceAndDigest() {
        jar("members"); jar("moderator"); jar("observer")
        val catalog = PluginCatalog.scan(root)
        val base = resolve("", catalog)
        for (domain in listOf("teams", "settings", "members", "moderation")) {
            assertEquals("none", base.effectiveValues["writers.$domain"])
            assertEquals(RoomSpecSourceKind.BUILTIN, base.fieldSources.getValue("writers.$domain").single().kind)
        }
        assertTrue(base.lobbyWriters.owners.isEmpty())
        val server = props("room.spec.writers.members=members")
        val selected = RoomSpecConfiguration.resolve(props("room.spec.writers.moderation=moderator"), catalog, serverDefaults = server)
        assertEquals("members", selected.lobbyWriters.members)
        assertEquals("moderator", selected.lobbyWriters.moderation)
        assertNull(selected.lobbyWriters.teams)
        assertNull(selected.lobbyWriters.settings)
        assertEquals(setOf("members", "moderator"), selected.requiredPlugins)
        assertFalse("observer" in selected.requiredPlugins)
        assertEquals(RoomSpecSourceKind.SERVER, selected.fieldSources.getValue("writers.members").single().kind)
        assertEquals(RoomSpecSourceKind.SPEC, selected.fieldSources.getValue("writers.moderation").single().kind)
        assertTrue("lobby-writer-support" in selected.runtimeChecks)
        assertNotEquals(base.effectiveDigest, selected.effectiveDigest)
        val inherited = RoomSpecConfiguration.resolve(props("room.spec.writers.members=@inherit"), catalog, serverDefaults = server)
        assertEquals("members", inherited.lobbyWriters.members)
        for (reset in listOf("none", "@default")) {
            val cleared = RoomSpecConfiguration.resolve(props("room.spec.writers.members=$reset"), catalog, serverDefaults = server)
            assertNull(cleared.lobbyWriters.members)
            assertTrue(cleared.requiredPlugins.isEmpty())
            assertEquals("none", cleared.effectiveValues["writers.members"])
        }
    }

    @Test fun writerSelectionRejectsUnknownDisabledCrossDomainAndApplicationOwners() {
        jar("p"); jar("q"); jar("app", "lifecycle=application")
        val catalog = PluginCatalog.scan(root)
        assertEquals(setOf("p", "q"), catalog.forLifecycle(tserver.runtime.plugin.PluginLifecycle.ROOM).map { it.id }.toSet())
        for (domain in listOf("teams", "settings", "members", "moderation")) {
            for (bad in listOf("", "p,q", "p:members", "other.p", "unknown", "app")) {
                assertThrows(IllegalArgumentException::class.java) { resolve("room.spec.writers.$domain=$bad", catalog) }
            }
            for (restriction in listOf("room.spec.plugins.disabled=p", "room.spec.plugins.enabled=q")) {
                assertThrows(IllegalArgumentException::class.java) { resolve("room.spec.writers.$domain=p\n$restriction", catalog) }
            }
        }
        assertThrows(IllegalArgumentException::class.java) { resolve("room.spec.writers.players=p", catalog) }
    }

    @Test fun lobbyGateSelectionIsIndependentExplicitlyGrantedRequiredAndDigested() {
        jar("p", "room.policy.providers.lobby_action_gates=p:guard")
        jar("unselected")
        val catalog = PluginCatalog.scan(root)
        val base = resolve("", catalog)
        assertTrue(base.lobbyActionGates.isEmpty())
        assertEquals("", base.effectiveValues["policies.lobby_action_gates"])
        assertTrue(base.policyGrants.values.none { PolicyDomain.LOBBY_ACTION_GATE in it })
        assertThrows(IllegalArgumentException::class.java) { resolve("room.spec.policies.lobby_action_gates=p:guard", catalog) }
        val selected = resolve("room.spec.policies.lobby_action_gates=p:guard\nroom.spec.grants.p.policy_domains=lobby_action_gates", catalog)
        assertEquals(setOf(PolicyId("p", "guard")), selected.lobbyActionGates)
        assertEquals(setOf("p"), selected.requiredPlugins)
        assertEquals(setOf("p"), selected.selectedPolicyProviders)
        assertEquals(setOf(PolicyDomain.LOBBY_ACTION_GATE), selected.policyGrants.getValue("p"))
        assertFalse(PolicyDomain.LOBBY_ACTION_GATE in selected.policyGrants.getValue("unselected"))
        assertTrue(selected.policySelection.startGates.isEmpty())
        assertTrue(selected.policySelection.admissionGates.isEmpty())
        assertNull(selected.policySelection.controller)
        assertTrue("native-lobby-gate-support" in selected.runtimeChecks)
        assertEquals(RoomSpecSourceKind.SPEC, selected.fieldSources.getValue("policies.lobby_action_gates").single().kind)
        assertNotEquals(base.effectiveDigest, selected.effectiveDigest)
        assertThrows(UnsupportedOperationException::class.java) { (selected.lobbyActionGates as MutableSet<*>).clear() }
    }

    @Test fun lobbyGateRejectsMissingDisabledUndeclaredAndWrongDomainOwners() {
        jar("p", "room.policy.providers.lobby_action_gates=p:guard\nroom.policy.providers.start_gates=p:start")
        jar("app", "lifecycle=application")
        val catalog = PluginCatalog.scan(root)
        val grant = "room.spec.grants.p.policy_domains=lobby_action_gates"
        for (selection in listOf("p:missing", "p:start", "unknown:guard", "app:guard", "p:guard,p:guard")) {
            assertThrows(IllegalArgumentException::class.java) { resolve("$grant\nroom.spec.policies.lobby_action_gates=$selection", catalog) }
        }
        for (restriction in listOf("room.spec.plugins.disabled=p", "room.spec.plugins.enabled=")) {
            assertThrows(IllegalArgumentException::class.java) { resolve("$grant\nroom.spec.policies.lobby_action_gates=p:guard\n$restriction", catalog) }
        }
        assertThrows(IllegalArgumentException::class.java) {
            RoomSpecConfiguration.resolve(props("$grant\nroom.spec.policies.lobby_action_gates=p:guard"), catalog,
                serverDefaults = props("room.spec.grants.p.policy_domains=start_gates"))
        }
        val tooMany = (1..65).joinToString(",") { "p:gate$it" }
        jar("p")
        assertThrows(IllegalArgumentException::class.java) { resolve("$grant\nroom.spec.policies.lobby_action_gates=$tooMany", PluginCatalog.scan(root)) }
    }

    @Test fun lobbyGateInheritanceResetAndUnsupportedBackendAreFailClosed() {
        jar("p", "room.policy.providers.lobby_action_gates=p:guard")
        val catalog = PluginCatalog.scan(root)
        val server = props("room.spec.policies.lobby_action_gates=p:guard\nroom.spec.grants.p.policy_domains=lobby_action_gates")
        val inherited = RoomSpecConfiguration.resolve(props("room.spec.policies.lobby_action_gates=@inherit"), catalog, serverDefaults = server)
        assertEquals(setOf(PolicyId("p", "guard")), inherited.lobbyActionGates)
        assertEquals(RoomSpecSourceKind.SERVER, inherited.fieldSources.getValue("policies.lobby_action_gates").single().kind)
        for (reset in listOf("", "@default")) {
            val spec = RoomSpecConfiguration.resolve(props("room.spec.policies.lobby_action_gates=$reset"), catalog, serverDefaults = server)
            assertTrue(spec.lobbyActionGates.isEmpty())
            assertTrue(spec.requiredPlugins.isEmpty())
        }
        val unsupported = RoomSpecDefaults(nativeLobbyGateSupported = false)
        val failure = assertThrows(IllegalArgumentException::class.java) { RoomSpecConfiguration.resolve(server, catalog, unsupported) }
        assertTrue(failure.message.orEmpty().contains("PROTOCOL"))
        assertTrue(RoomSpecConfiguration.resolve(Properties(), catalog, unsupported).lobbyActionGates.isEmpty())
        val configuration = Files.createDirectories(root.resolve("config")).resolve("server.properties")
        Files.writeString(configuration, server.entries.joinToString("\n") { "${it.key}=${it.value}" }, Charsets.UTF_8)
        assertThrows(IllegalArgumentException::class.java) {
            ServerConfiguration.load(root).resolveRoomSpec(catalog, type = StandardRoomTypes.ENTRY,
                builtinComponents = setOf(StandardRoomComponents.ENTRY_PROTOCOL), supportedTypes = setOf(StandardRoomTypes.ENTRY))
        }
    }

    @Test fun lobbyGateRecommendationsArePinnedAndCannotGrantAuthority() {
        jar("p", """
            room.policy.providers.lobby_action_gates=p:guard
            room.recommendations=baseline
            room.recommendation.baseline.policies.lobby_action_gates=p:guard
        """.trimIndent())
        val catalog = PluginCatalog.scan(root)
        assertTrue(resolve("", catalog).lobbyActionGates.isEmpty())
        val imported = "room.spec.recommendations.import=${pin(catalog, "p")}"
        assertThrows(IllegalArgumentException::class.java) { resolve(imported, catalog) }
        val selected = resolve("$imported\nroom.spec.grants.p.policy_domains=lobby_action_gates", catalog)
        assertEquals(setOf(PolicyId("p", "guard")), selected.lobbyActionGates)
        assertEquals(RoomSpecSourceKind.RECOMMENDATION, selected.fieldSources.getValue("policies.lobby_action_gates").single().kind)
        assertEquals(setOf("policies.lobby_action_gates"), selected.recommendationImports.single().appliedFields)
        assertTrue(resolve("$imported\nroom.spec.policies.lobby_action_gates=", catalog).lobbyActionGates.isEmpty())
        for (field in listOf("grants.p.policy_domains=lobby_action_gates", "writers.members=p", "writers.moderation=p")) {
            jar("p", "room.policy.providers.lobby_action_gates=p:guard\nroom.recommendations=baseline\nroom.recommendation.baseline.$field")
            assertTrue(PluginCatalog.scan(root).descriptors.isEmpty(), field)
        }
    }

    @Test fun delegatedConfigurationKeysStillRejectMisspelledExtensionFields() {
        val properties = props("room.spec.writers.members=none\nroom.spec.writers.moderation=none\nroom.spec.policies.lobby_action_gates=")
        assertTrue(unknownServerConfigurationKeys(properties).isEmpty())
        assertEquals(3, RoomSpecConfiguration.parse(properties).values.size)
        assertThrows(IllegalArgumentException::class.java) { RoomSpecConfiguration.parse(props("room.spec.policies.lobby_action_gate=")) }
    }

    private fun resolve(text: String, catalog: PluginCatalog) = RoomSpecConfiguration.resolve(props(text), catalog)
    private fun props(text: String) = Properties().apply { text.reader().use(::load) }
    private fun recommendation(owner: String, name: String) = "room.policy.providers.controller=$owner:$name\nroom.recommendations=baseline\nroom.recommendation.baseline.policies.controller=$owner:$name"
    private fun pin(catalog: PluginCatalog, owner: String, name: String = "baseline"): String {
        val descriptor = catalog.descriptors.single { it.id == owner }
        return "$owner:$name@${descriptor.version}#${descriptor.roomSpecMetadata.recommendations.getValue(name).digest}"
    }
    /** Descriptor-only independent jars: resolution must never try to load this absent entry class. */
    private fun jar(id: String, extra: String = "", version: String = "1.0") {
        val descriptor = "id=$id\nname=$id\nauthor=test\nversion=$version\napi-version=${PluginApiLevel.CURRENT}\nmain=external.UnloadedPlugin\n$extra\n"
        JarOutputStream(Files.newOutputStream(root.resolve("$id.jar"))).use {
            it.putNextEntry(JarEntry("tserver-plugin.properties")); it.write(descriptor.toByteArray(Charsets.UTF_8)); it.closeEntry()
        }
    }
}
