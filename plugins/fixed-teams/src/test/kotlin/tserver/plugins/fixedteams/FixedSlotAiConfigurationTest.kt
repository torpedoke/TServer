package tserver.plugins.fixedteams

import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.charset.StandardCharsets.UTF_8
import java.nio.file.Files
import java.nio.file.Path
import java.util.Properties

class FixedSlotAiConfigurationTest {
    @Test fun bootstrapDefaultIsDisabledAndSlotIsZeroBased(@TempDir dir: Path) {
        assertNull(FixedTeamsConfiguration.load(dir).bootstrapAiSlot)
        assertTrue(Files.readString(dir.resolve("fixed-teams.properties"), UTF_8).contains("bootstrapAiSlot="))
        Files.writeString(dir.resolve("fixed-teams.properties"), "enabled=true\nbootstrapAiSlot=1\nslot.1=1\n", UTF_8)
        assertEquals(1, FixedTeamsConfiguration.load(dir).bootstrapAiSlot)
        Files.writeString(dir.resolve("fixed-teams.properties"), "bootstrapAiSlot=0\nslot.0=4\n", UTF_8)
        assertEquals(0, FixedTeamsConfiguration.load(dir).bootstrapAiSlot)
    }

    @Test fun invalidBootstrapSlotsAndConflictingModesFailBeforeRegistration(@TempDir dir: Path) {
        listOf("bootstrapAiSlot=-1\nslot.1=1\n", "bootstrapAiSlot=x\nslot.1=1\n",
            "bootstrapAiSlot=2147483648\nslot.1=1\n", "bootstrapAiSlot=1\nslot.0=0\n",
            "bootstrapAiSlot=1\nmode=ffa\n", "bootstrapAiSlot=1.0\nslot.1=1\n").forEach { config ->
            Files.writeString(dir.resolve("fixed-teams.properties"), config, UTF_8)
            assertThrows(RuntimeException::class.java) { FixedTeamsConfiguration.load(dir) }
        }
    }

    @Test fun descriptorUsesApplicantProviderNotRoomAdmissionGate() {
        val descriptor = Properties().apply {
            requireNotNull(FixedTeamsPlugin::class.java.getResourceAsStream("/tserver-plugin.properties")).use { load(it) }
        }
        assertEquals(tserver.api.PluginApiLevel.CURRENT.toString(), descriptor.getProperty("api-version"))
        assertEquals("tserver-fixed-teams:bootstrap-ai", descriptor.getProperty("room.policy.providers.connection_admission"))
        assertEquals("tserver-fixed-teams:fixed-teams", descriptor.getProperty("room.policy.providers.start_gates"))
        assertNull(descriptor.getProperty("room.policy.providers.admission_gates"))
        assertFalse(descriptor.getProperty("host-capabilities.required").contains("core.room.policies"))
        assertEquals("tserver-fixed-teams:bootstrap-ai", descriptor.getProperty("room.recommendation.bootstrap-ai.policies.connection_admission"))
    }
}
