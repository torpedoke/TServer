package tserver.runtime

import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import tserver.api.PluginApiLevel
import tserver.api.policy.PolicyId
import tserver.room.RoomComponentId
import tserver.runtime.plugin.PluginCatalog
import tserver.runtime.plugin.RoomPluginMetadata
import tserver.runtime.plugin.roomConfigurationDigest
import tserver.runtime.room.RoomSpecPolicyDomain
import java.nio.file.Files
import java.nio.file.Path
import java.util.Properties
import java.util.jar.JarEntry
import java.util.jar.JarOutputStream

class RoomPluginMetadataTest {
    @Test fun presentationDeclarationsRemainOwnedAndCannotGrantOrSelectThemselves() {
        val metadata = parse("""
            room.presentation.providers.welcome=p:welcome
            room.recommendations=baseline
            room.recommendation.baseline.presentations.welcome=p:welcome
        """.trimIndent())
        assertEquals(setOf(tserver.api.presentation.PresentationId("p", "welcome")),
            metadata.presentationProviders[tserver.api.presentation.PresentationSlot.WELCOME])
        for (bad in listOf(
            "room.presentation.providers.welcome=q:welcome",
            "room.presentation.providers.unknown=p:welcome",
            "room.presentation.selected.welcome=p:welcome"
        )) assertThrows(IllegalArgumentException::class.java) { parse(bad) }
        assertThrows(IllegalArgumentException::class.java) { parse("""
            room.recommendations=baseline
            room.recommendation.baseline.presentations.welcome=p:undeclared
        """.trimIndent()) }
        assertThrows(IllegalArgumentException::class.java) { parse("""
            room.recommendations=baseline
            room.recommendation.baseline.grants.p.presentation_slots=welcome
        """.trimIndent()) }
    }

    @Test fun componentAndPolicyNamesBelongToDescriptorOwner() {
        val metadata = parse("room.components.ids=p.flow\nroom.policy.providers.controller=p:leader", true)
        assertEquals(setOf(RoomComponentId("p.flow")), metadata.components)
        assertEquals(setOf(PolicyId("p", "leader")), metadata.providers[RoomSpecPolicyDomain.CONTROLLER])
        for (value in listOf("room.components.ids=q.flow", "room.components.ids=core.entry.flow", "room.policy.providers.controller=q:leader")) {
            assertThrows(IllegalArgumentException::class.java) { parse(value, true) }
        }
        assertThrows(IllegalArgumentException::class.java) { parse("room.components.ids=p.flow") }
    }

    @Test fun recommendationsCannotGrantAuthorityOrCrossOwnerNamespace() {
        for (value in listOf("grants.p.policy_domains=controller", "budgets.max_components=200", "plugins.enabled=q", "room_ref=forged",
            "policies.controller=q:leader", "policies.controller=p:undeclared", "components=q.flow")) {
            assertThrows(IllegalArgumentException::class.java) { parse("room.recommendations=base\nroom.recommendation.base.$value", true) }
        }
    }

    @Test fun legacyPolicyFieldsRemainInertAndUnknownNewFieldsFail() {
        val legacy = parse("room.policies.controller=p:leader\nroom.policies.start_gates=p:ready")
        assertTrue(legacy.providers.isEmpty())
        assertTrue(legacy.recommendations.isEmpty())
        for (text in listOf("room.policy.providers.unknown=p:a", "room.recommendation.unlisted.include_defaults=false",
            "room.components.typo=p.flow", "room.recommendations=empty")) {
            assertThrows(IllegalArgumentException::class.java) { parse(text) }
        }
    }

    @Test fun canonicalDigestAndRecommendationPayloadAreImmutable() {
        val a = parse("room.recommendations=base\nroom.recommendation.base.include_defaults=false\nroom.recommendation.base.policies.start_gates=")
        val b = parse("room.recommendation.base.policies.start_gates=\nroom.recommendation.base.include_defaults=false\nroom.recommendations=base")
        val recommendation = a.recommendations.getValue("base")
        assertEquals(recommendation.digest, b.recommendations.getValue("base").digest)
        assertNotEquals(roomConfigurationDigest(mapOf("ab" to "c")), roomConfigurationDigest(mapOf("a" to "bc")))
        assertThrows(UnsupportedOperationException::class.java) { (recommendation.fields as MutableMap<*, *>).clear() }
        assertThrows(UnsupportedOperationException::class.java) { (a.recommendations as MutableMap<*, *>).clear() }
    }

    @Test fun malformedMetadataIsRejectedByRealCatalogBeforeLoading(@TempDir root: Path) {
        fun jar(id: String, fields: String) {
            val descriptor = "id=$id\nname=$id\nauthor=test\nversion=1\napi-version=${PluginApiLevel.CURRENT}\nmain=external.NeverLoaded\n$fields\n"
            JarOutputStream(Files.newOutputStream(root.resolve("$id.jar"))).use {
                it.putNextEntry(JarEntry("tserver-plugin.properties")); it.write(descriptor.toByteArray(Charsets.UTF_8)); it.closeEntry()
            }
        }
        jar("valid", "room.policy.providers.controller=valid:leader")
        jar("cross", "room.policy.providers.controller=valid:leader")
        jar("grant", "room.recommendations=base\nroom.recommendation.base.grants.grant.consume=core.connection@1")
        val catalog = PluginCatalog.scan(root)
        assertEquals(listOf("valid"), catalog.descriptors.map { it.id })
        assertEquals(PluginApiLevel.CURRENT, catalog.descriptors.single().apiVersion)
    }

    @Test fun absentAndExplicitEmptyComponentDeclarationsRemainDistinct() {
        val absent = parse("", true)
        val empty = parse("room.components.ids=", true)
        assertFalse(absent.hasComponentDeclaration)
        assertTrue(empty.hasComponentDeclaration)
        assertTrue(empty.components.isEmpty())
        assertTrue(parse("room.components.ids=p.flow", true).hasComponentDeclaration)
        assertThrows(UnsupportedOperationException::class.java) { (empty.components as MutableSet<*>).clear() }
    }

    @Test fun incompleteAndMisspelledReservedMetadataNamespacesFailClosed(@TempDir root: Path) {
        val invalid = listOf("room.policy.providers=p:leader", "room.policy=p:leader", "room.policy.provider.controller=p:leader",
            "room.components=p.flow", "room.recommendation=base", "room.recommendations.baseline.include_defaults=false")
        invalid.forEachIndexed { index, fields ->
            assertThrows(IllegalArgumentException::class.java) { parse(fields, true) }
            val directory = root.resolve("case-$index")
            descriptorJar(directory, "p", "room-components=true\n$fields")
            assertTrue(PluginCatalog.scan(directory).descriptors.isEmpty())
        }
        val legacy = parse("room.policies.controller=default\nroom.policies.unknown=ignored")
        assertTrue(legacy.providers.isEmpty())
        assertTrue(legacy.recommendations.isEmpty())
    }

    @Test fun exactCoreOwnerIsRejectedForBothLifecyclesButCoreToolsRemainsValid(@TempDir root: Path) {
        val cases = listOf("", "lifecycle=application", "room.policy.providers.controller=core:leader",
            "room-components=true\nroom.components.ids=")
        cases.forEachIndexed { index, fields ->
            val directory = root.resolve("case-$index")
            descriptorJar(directory, "core", fields)
            assertTrue(PluginCatalog.scan(directory).descriptors.isEmpty())
        }
        assertThrows(IllegalArgumentException::class.java) { RoomPluginMetadata.parse("core", Properties(), false) }
        val accepted = root.resolve("accepted")
        descriptorJar(accepted, "core-tools", "room-components=true\nroom.components.ids=core-tools.flow\nroom.policy.providers.controller=core-tools:leader")
        assertEquals(listOf("core-tools"), PluginCatalog.scan(accepted).descriptors.map { it.id })
    }

    @Test fun anEmptyComponentDeclarationStillBelongsToRoomLifecycle(@TempDir root: Path) {
        descriptorJar(root, "app", "lifecycle=application\nroom.components.ids=")
        assertTrue(PluginCatalog.scan(root).descriptors.isEmpty())
    }

    @Test fun recommendationBuiltinControlUsesAtDefaultAndKeepsInternalSentinel() {
        val prefix = "room.recommendations=base\nroom.recommendation.base.policies.controller="
        val recommendation = parse(prefix + "@default").recommendations.getValue("base")
        assertEquals("default", recommendation.fields["policies.controller"])
        for (value in listOf("default", "inherit", "", "@inherit")) {
            assertThrows(IllegalArgumentException::class.java) { parse(prefix + value) }
        }
    }

    private fun descriptorJar(directory: Path, id: String, fields: String) {
        Files.createDirectories(directory)
        val descriptor = "id=$id\nname=$id\nauthor=test\nversion=1\napi-version=${PluginApiLevel.CURRENT}\nmain=external.NeverLoaded\n$fields\n"
        JarOutputStream(Files.newOutputStream(directory.resolve("$id.jar"))).use {
            it.putNextEntry(JarEntry("tserver-plugin.properties")); it.write(descriptor.toByteArray(Charsets.UTF_8)); it.closeEntry()
        }
    }

    private fun parse(text: String, contributor: Boolean = false): RoomPluginMetadata = RoomPluginMetadata.parse("p",
        Properties().apply { text.reader().use(::load) }, contributor)
}
