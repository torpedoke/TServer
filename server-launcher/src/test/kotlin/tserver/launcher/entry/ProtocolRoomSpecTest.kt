package tserver.launcher.entry

import tserver.launcher.bootstrap.RoomSpecConfiguration
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import tserver.room.*
import tserver.runtime.plugin.PluginCatalog
import tserver.runtime.room.RoomSpecDefaults
import java.util.Properties

class ProtocolRoomSpecTest {
    private fun spec(text: String) = RoomSpecConfiguration.resolve(Properties().apply { load(text.reader()) },
        PluginCatalog.empty(), RoomSpecDefaults(roomType = StandardRoomTypes.ENTRY,
            builtinComponents = setOf(StandardRoomComponents.ENTRY_PROTOCOL, StandardRoomComponents.ENTRY_SERVICES),
            connectionAdmissionSupported = false))

    @Test fun typeDefaultOrExplicitBuiltInProtocolSatisfiesPhysicalPlacement() {
        spec("").requireProtocolPlacement()
        spec("room.spec.type=core.room\nroom.spec.include_defaults=false\nroom.spec.components=core.entry.protocol").requireProtocolPlacement()
    }

    @Test fun excludedOrOmittedListenerIsRejectedBeforeAnyFactoryRuns() {
        for (input in listOf("room.spec.excluded_defaults=core.entry.protocol", "room.spec.include_defaults=false",
            "room.spec.type=core.room", "room.spec.components=core.entry.flow\nroom.spec.include_defaults=false")) {
            assertThrows(IllegalArgumentException::class.java) { spec(input).requireProtocolPlacement() }
        }
    }

    @Test fun clearingEntryFlowDoesNotRemoveTheListenerDefault() {
        spec("room.spec.components=").requireProtocolPlacement()
    }

    @Test fun cleanupDiagnosticsOverrideRetainedReadyComponentState() {
        assertEquals("CLEANUP_PENDING", entryRoomConfigurationState(true, true, true, null, ComposedRoomState.READY))
        assertEquals("STOPPING", entryRoomConfigurationState(true, true, false, null, ComposedRoomState.READY))
        assertEquals("CLOSED", entryRoomConfigurationState(true, false, false, null, ComposedRoomState.CLOSED))
        assertEquals("SELECTED_POLICY_REVOKED", entryRoomConfigurationState(false, true, false, "SELECTED_POLICY_REVOKED", ComposedRoomState.READY))
        assertEquals("READY", entryRoomConfigurationState(false, true, false, null, ComposedRoomState.READY))
    }
}
