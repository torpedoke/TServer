package tserver.launcher.bootstrap

import tserver.launcher.entry.requireProtocolPlacement
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import tserver.api.Plugin
import tserver.api.PluginApiLevel
import tserver.api.room.*
import tserver.room.*
import tserver.runtime.plugin.*
import tserver.runtime.policy.RoomPolicyRuntime
import tserver.runtime.room.*
import java.io.File
import java.nio.file.Files
import java.nio.file.Path
import java.util.UUID
import java.util.jar.JarEntry
import java.util.jar.JarOutputStream
import javax.tools.ToolProvider

/** Real UTF-8 server.properties -> the production spec binding -> an independently compiled JAR. */
class RoomSpecProductionIntegrationTest {
    @TempDir lateinit var root: Path
    private val server = ServerRef(ClusterId("test"), ServerId("configured"))
    private val component = RoomComponentId("probe.signal")
    private val signal = RoomCapabilityKey(RoomCapabilityId("probe.signal"), Runnable::class.java)
    private val pluginDir get() = root.resolve("plugins")

    @Test fun configuredComponentAndSelectedPolicyShareOneInstanceBehindAdmissionBarrier() {
        val catalog = jar()
        val spec = configure(catalog, "room.spec.components=probe.signal\nroom.spec.policies.controller=probe:pick")
        assertNull(spec.appliedRevision)
        val ref = ref()
        val policies = RoomPolicyRuntime(ref, spec.policySelection)
        val builder = builder(spec)
        spec.createPluginHost(pluginDir, catalog, builder, server, ref, policyRuntime = policies).use { host ->
            assertTrue(host.open() is RoomResult.Value)
            assertEquals(setOf("probe"), host.enabledPluginIds())
            assertEquals(AdmissionDecision.OPEN, host.room!!.admissionDecision())
            assertTrue(policies.validateSelection().isEmpty())
            assertEquals(listOf("enable:true:false", "signal"), events())
        }
        assertEquals(1, events().count { it.startsWith("enable:") })
        assertEquals(1, events().count { it == "disable" })
        assertTrue(events().indexOf("resource-close") < events().indexOf("component-close"))
        policies.close()
    }

    @Test fun installationDoesNotSelectRecommendationOrConstructUnselectedComponent() {
        val catalog = jar()
        val spec = configure(catalog, "")
        assertTrue(spec.components.isEmpty())
        assertNull(spec.policySelection.controller)
        assertTrue(spec.recommendationImports.isEmpty())
        val ref = ref(); val policies = RoomPolicyRuntime(ref)
        spec.createPluginHost(pluginDir, catalog, builder(spec), server, ref, policyRuntime = policies).use { host ->
            assertTrue(host.open() is RoomResult.Value)
            assertEquals(listOf("enable:false:false"), events())
        }
        assertFalse("component-close" in events())
        policies.close()
    }

    @Test fun explicitPinnedRecommendationRunsThroughTheSameProductionBinding() {
        val catalog = jar()
        val recommendation = catalog.descriptors.single().roomSpecMetadata.recommendations.getValue("baseline")
        assertTrue(roomRecommendationReport(catalog).contains("probe:baseline@1#" + recommendation.digest))
        val spec = configure(catalog, "room.spec.recommendations.import=probe:baseline@1#" + recommendation.digest)
        assertEquals(setOf(component), spec.components)
        assertEquals("probe:pick", spec.policySelection.controller.toString())
        assertTrue(spec.recommendationImports.single().appliedFields.contains("components"))
        val ref = ref(); val policies = RoomPolicyRuntime(ref, spec.policySelection)
        spec.createPluginHost(pluginDir, catalog, builder(spec), server, ref, policyRuntime = policies).use { host ->
            assertTrue(host.open() is RoomResult.Value)
            assertEquals(listOf("enable:true:false", "signal"), events())
        }
        policies.close()
    }

    @Test fun excludedTypeDefaultNeverConstructsItsFactory() {
        val catalog = jar()
        val spec = configure(catalog, "room.spec.type=core.entry\nroom.spec.include_defaults=true\nroom.spec.excluded_defaults=core.entry.protocol\nroom.spec.components=probe.signal")
        assertThrows(IllegalArgumentException::class.java) { spec.requireProtocolPlacement() }
        var defaultConstructed = false
        val builder = builder(spec)
        builder.registerHostComponent(RoomComponentDefinition(StandardRoomComponents.ENTRY_PROTOCOL, emptySet())) {
            defaultConstructed = true; error("Excluded default was constructed")
        }
        val ref = ref(); val policies = RoomPolicyRuntime(ref)
        spec.createPluginHost(pluginDir, catalog, builder, server, ref, policyRuntime = policies).use { host ->
            assertTrue(host.open() is RoomResult.Value)
            assertFalse(defaultConstructed)
            assertEquals(listOf("enable:true:false", "signal"), events())
        }
        policies.close()
    }

    @Test fun loadedSpecStaysFrozenAcrossRecreationUntilConfigurationIsReadAgain() {
        val catalog = jar()
        val loaded = configure(catalog, "room.spec.components=probe.signal\nroom.spec.desired_revision=1")
        fun openFrozen() {
            val ref = ref(); val policies = RoomPolicyRuntime(ref, loaded.policySelection)
            loaded.createPluginHost(pluginDir, catalog, builder(loaded), server, ref, policyRuntime = policies).use { host ->
                assertTrue(host.open() is RoomResult.Value)
                assertEquals("enable:true:false", events().last { it.startsWith("enable:") })
            }
            policies.close()
        }
        openFrozen()
        val newlyRead = configure(catalog, "room.spec.components=\nroom.spec.desired_revision=2")
        openFrozen()
        assertEquals(1L, loaded.desiredRevision)
        assertEquals(setOf(component), loaded.components)
        assertEquals(2L, newlyRead.desiredRevision)
        assertTrue(newlyRead.components.isEmpty())
        assertNotEquals(loaded.effectiveDigest, newlyRead.effectiveDigest)
    }

    @Test fun permissionAndUnknownSelectionFailuresOccurBeforePluginEnable() {
        val catalog = jar()
        for (extra in listOf("room.spec.components=missing.component", "room.spec.grants.probe.consume=\nroom.spec.plugins.required=missing",
            "room.spec.policies.controller=probe:pick\nroom.spec.grants.probe.policy_domains=")) {
            assertThrows(IllegalArgumentException::class.java) { configure(catalog, extra) }
            assertFalse(Files.exists(pluginDir.resolve("probe/events.txt")))
        }
    }

    @Test fun selectedConfigurationCannotBorrowAnAbsentForeignOrDifferentPolicyRuntime() {
        val catalog = jar()
        val spec = configure(catalog, "room.spec.policies.controller=probe:pick")
        val target = ref()
        builder(spec).use { assembly ->
            assertThrows(IllegalArgumentException::class.java) { spec.createPluginHost(pluginDir, catalog, assembly, server, target) }
        }
        for (runtime in listOf(RoomPolicyRuntime(target), RoomPolicyRuntime(ref(), spec.policySelection))) {
            builder(spec).use { assembly ->
                assertThrows(IllegalArgumentException::class.java) {
                    spec.createPluginHost(pluginDir, catalog, assembly, server, target, policyRuntime = runtime)
                }
            }
            runtime.close()
        }
        val runtime = RoomPolicyRuntime(target, spec.policySelection)
        val foreign = ConnectionAdmissionRuntime(ref(), supported = true)
        builder(spec).use { assembly ->
            assertThrows(IllegalArgumentException::class.java) {
                spec.createPluginHost(pluginDir, catalog, assembly, server, target, policyRuntime = runtime, connectionAdmission = foreign)
            }
        }
        foreign.close(); runtime.close()
        assertFalse(Files.exists(pluginDir.resolve("probe/events.txt")))
    }

    @Test fun contributionWithoutProvideGrantFailsBeforeAdmission() {
        val catalog = jar()
        val spec = configure(catalog, "room.spec.components=probe.signal\nroom.spec.grants.probe.provide=")
        val ref = ref(); val policies = RoomPolicyRuntime(ref)
        val host = spec.createPluginHost(pluginDir, catalog, builder(spec), server, ref, policyRuntime = policies)
        assertTrue(host.open() is RoomResult.Rejected)
        assertNotEquals(AdmissionDecision.OPEN, host.room?.admissionDecision())
        assertFalse(Files.exists(pluginDir.resolve("probe/events.txt")))
        host.close(); policies.close()
    }

    @Test fun failedUnselectedOptionalContributorDoesNotPreventAnUnrelatedRoom() {
        val catalog = jar()
        val spec = configure(catalog, "room.spec.grants.probe.provide=")
        val ref = ref(); val policies = RoomPolicyRuntime(ref)
        spec.createPluginHost(pluginDir, catalog, builder(spec), server, ref, policyRuntime = policies).use { host ->
            assertTrue(host.open() is RoomResult.Value)
            assertTrue(host.enabledPluginIds().isEmpty())
            assertEquals(AdmissionDecision.OPEN, host.room!!.admissionDecision())
        }
        assertFalse(Files.exists(pluginDir.resolve("probe/events.txt")))
        policies.close()
    }

    @Test fun duplicateCapabilityFromConfiguredComponentsFailsBeforeTheirFactoriesRun() {
        val catalog = jar()
        val spec = configure(catalog, "room.spec.components=probe.signal,core.duplicate")
        var created = false
        val builder = builder(spec)
        builder.registerHostComponent(RoomComponentDefinition(RoomComponentId("core.duplicate"), setOf(signal))) {
            created = true; error("Must not create conflicting components")
        }
        val ref = ref(); val policies = RoomPolicyRuntime(ref)
        val host = spec.createPluginHost(pluginDir, catalog, builder, server, ref, policyRuntime = policies)
        assertTrue(host.open() is RoomResult.Rejected)
        assertFalse(created)
        assertFalse(Files.exists(pluginDir.resolve("probe/events.txt")))
        host.close(); policies.close()
    }

    @Test fun selectedProviderMustActuallyRegisterAndEnableBeforeAdmission() {
        val catalog = jar()
        for (marker in listOf("skip-policy", "fail-enable")) {
            val data = Files.createDirectories(pluginDir.resolve("probe"))
            Files.writeString(data.resolve(marker), "test")
            val spec = configure(catalog, "room.spec.components=probe.signal\nroom.spec.policies.controller=probe:pick")
            val ref = ref(); val policies = RoomPolicyRuntime(ref, spec.policySelection)
            val host = spec.createPluginHost(pluginDir, catalog, builder(spec), server, ref, policyRuntime = policies)
            assertTrue(host.open() is RoomResult.Rejected)
            assertNotEquals(AdmissionDecision.OPEN, host.room?.admissionDecision())
            host.close(); policies.close()
            Files.delete(data.resolve(marker))
        }
    }

    @Test fun resourceBudgetIsEnforcedByTheProductionSpecBinding() {
        val catalog = jar()
        val spec = configure(catalog, "room.spec.components=probe.signal\nroom.spec.plugins.required=probe\nroom.spec.grants.probe.budget.max_resources=1")
        val ref = ref(); val policies = RoomPolicyRuntime(ref)
        val host = spec.createPluginHost(pluginDir, catalog, builder(spec), server, ref, policyRuntime = policies)
        assertTrue(host.open() is RoomResult.Rejected, "policy registration plus owned resource must exceed one slot")
        assertNotEquals(AdmissionDecision.OPEN, host.room?.admissionDecision())
        host.close(); policies.close()
    }

    private fun configure(catalog: PluginCatalog, extra: String): ResolvedRoomSpec {
        val fields = linkedMapOf("room.spec.type" to "core.room", "room.spec.include_defaults" to "false",
            "room.spec.grants.probe.consume" to "probe.signal@1", "room.spec.grants.probe.provide" to "probe.signal@1")
        extra.lineSequence().filter { it.isNotBlank() }.forEach { fields[it.substringBefore('=')] = it.substringAfter('=') }
        val config = Files.createDirectories(root.resolve("config")).resolve("server.properties")
        Files.writeString(config, fields.entries.joinToString("\n") { it.key + "=" + it.value }, Charsets.UTF_8)
        return ServerConfiguration.load(root).resolveRoomSpec(catalog,
            type = StandardRoomTypes.ROOM, supportedTypes = setOf(StandardRoomTypes.ROOM, StandardRoomTypes.ENTRY),
            builtinComponents = setOf(StandardRoomComponents.ENTRY_PROTOCOL, RoomComponentId("core.duplicate")))
    }
    private fun builder(spec: ResolvedRoomSpec) = RoomCompositionBuilder(spec.limits.maxComponents, spec.limits.maxComponentsPerPlugin)
    private fun ref() = RoomRef(server, RoomInstanceId(UUID.randomUUID().toString()))
    private fun events() = Files.readAllLines(pluginDir.resolve("probe/events.txt"), Charsets.UTF_8)

    private fun jar(): PluginCatalog {
        Files.createDirectories(pluginDir)
        val source = root.resolve("ConfiguredProbe.java")
        requireNotNull(javaClass.getResourceAsStream("/room-spec/ConfiguredProbe.java")).use { Files.copy(it, source) }
        val classes = Files.createDirectories(root.resolve("compiled"))
        val compiler = requireNotNull(ToolProvider.getSystemJavaCompiler())
        val diagnostics = javax.tools.DiagnosticCollector<javax.tools.JavaFileObject>()
        compiler.getStandardFileManager(diagnostics, null, Charsets.UTF_8).use { manager ->
            val cp = listOf(Plugin::class.java, RoomRef::class.java, Unit::class.java)
                .map { Path.of(it.protectionDomain.codeSource.location.toURI()).toString() }.distinct().joinToString(File.pathSeparator)
            assertTrue(compiler.getTask(null, manager, diagnostics,
                listOf("-encoding", "UTF-8", "-proc:none", "-classpath", cp, "-d", classes.toString()), null,
                manager.getJavaFileObjects(source.toFile())).call(), diagnostics.diagnostics.joinToString("\n"))
        }
        JarOutputStream(Files.newOutputStream(pluginDir.resolve("probe.jar"))).use { jar ->
            jar.putNextEntry(JarEntry("tserver-plugin.properties"))
            jar.write(("id=probe\nname=Configured probe\nversion=1\nauthor=Tests\napi-version=" + PluginApiLevel.CURRENT + "\n" +
                "main=independent.ConfiguredProbe\nroom-components=true\nroom.components.ids=probe.signal\n" +
                "room-capabilities.optional=probe.signal@1\nroom.policy.providers.controller=probe:pick\n" +
                "room.recommendations=baseline\nroom.recommendation.baseline.components=probe.signal\n" +
                "room.recommendation.baseline.policies.controller=probe:pick\n").toByteArray(Charsets.UTF_8))
            jar.closeEntry()
            Files.walk(classes).use { paths -> paths.filter(Files::isRegularFile).forEach { file ->
                jar.putNextEntry(JarEntry(classes.relativize(file).toString().replace(File.separatorChar, '/')))
                Files.copy(file, jar); jar.closeEntry()
            } }
        }
        return PluginCatalog.scan(pluginDir)
    }
}
