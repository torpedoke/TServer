package tserver.api.room

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.parallel.Isolated
import tserver.room.RoomCapabilityId

@Isolated("RED mutations temporarily modify the shared standard capability registry")
class StandardRoomCapabilityContractsTest {
    @Test
    fun c1StandardBindingsKeepDeclarationOrderAndOriginalKeys() {
        assertStandardBindings()
    }

    @Test
    fun c1KotlinMutableMapCannotReplaceBinding() = withRestoredBindings {
        mutableBindings().put(StandardRoomCapabilityContracts.CONNECTION.id, StandardRoomCapabilityContracts.QUESTION)
    }

    @Test
    fun c1KotlinMutableMapCannotRemoveBinding() = withRestoredBindings {
        mutableBindings().remove(StandardRoomCapabilityContracts.CONNECTION.id)
    }

    @Test
    fun c1KotlinMutableEntryCannotReplaceBinding() = withRestoredBindings {
        mutableBindings().entries.first { it.key == StandardRoomCapabilityContracts.CONNECTION.id }
            .setValue(StandardRoomCapabilityContracts.QUESTION)
    }

    @Test
    fun c1JavaMapCannotReplaceBinding() = withRestoredBindings {
        javaBindings().put(StandardRoomCapabilityContracts.CONNECTION.id, StandardRoomCapabilityContracts.QUESTION)
    }

    @Test
    fun c1JavaMapCannotRemoveBinding() = withRestoredBindings {
        javaBindings().remove(StandardRoomCapabilityContracts.CONNECTION.id)
    }

    @Test
    fun c1JavaMapEntryCannotReplaceBinding() = withRestoredBindings {
        javaBindings().entrySet().first { it.key == StandardRoomCapabilityContracts.CONNECTION.id }
            .setValue(StandardRoomCapabilityContracts.QUESTION)
    }

    private fun withRestoredBindings(mutation: () -> Unit) {
        val bindings = StandardRoomCapabilityContracts.bindings
        val original = bindings.entries.map { it.key to it.value }
        try {
            assertThrows(UnsupportedOperationException::class.java) { mutation() }
            assertStandardBindings()
        } finally {
            // RED assertions can fail after mutating the live map. Restore order and the
            // original key/value objects before another test observes the shared registry.
            if (bindings.entries.map { it.key to it.value } != original) {
                val mutable = mutableBindings()
                mutable.clear()
                original.forEach { (id, key) -> mutable[id] = key }
            }
        }
    }

    private fun assertStandardBindings() {
        val expected = listOf(
            StandardRoomCapabilityContracts.CONNECTION,
            StandardRoomCapabilityContracts.QUESTION,
            StandardRoomCapabilityContracts.REDIRECT,
            StandardRoomCapabilityContracts.CONNECTION_IDENTITY,
            StandardRoomCapabilityContracts.AUTHENTICATION,
            StandardRoomCapabilityContracts.ENTRY_ROUTING,
            StandardRoomCapabilityContracts.GAME_ENGINE,
            StandardRoomCapabilityContracts.AUTHORITATIVE_GAME,
            StandardRoomCapabilityContracts.START_GAME,
            StandardRoomCapabilityContracts.BATTLEROOM,
            StandardRoomCapabilityContracts.ROSTER,
            StandardRoomCapabilityContracts.PLAYER_CHAT,
            StandardRoomCapabilityContracts.SERVER_MESSAGES,
            StandardRoomCapabilityContracts.COMMANDS,
            StandardRoomCapabilityContracts.NATIVE_UI_ACTIONS,
            StandardRoomCapabilityContracts.ROOM_OPTIONS,
            StandardRoomCapabilityContracts.MAPS,
        )
        val bindings = StandardRoomCapabilityContracts.bindings
        assertEquals(expected.map { it.id }, bindings.keys.toList())
        expected.zip(bindings.entries).forEach { (key, entry) ->
            assertSame(key.id, entry.key)
            assertSame(key, entry.value)
            assertSame(key, StandardRoomCapabilityContracts.standardContractFor(key.id))
        }
        assertNull(StandardRoomCapabilityContracts.standardContractFor(RoomCapabilityId("test.custom")))
    }

    @Suppress("UNCHECKED_CAST")
    private fun mutableBindings(): MutableMap<RoomCapabilityId, RoomCapabilityKey<*>> =
        StandardRoomCapabilityContracts.bindings as MutableMap<RoomCapabilityId, RoomCapabilityKey<*>>

    @Suppress("PLATFORM_CLASS_MAPPED_TO_KOTLIN", "UNCHECKED_CAST")
    private fun javaBindings(): java.util.Map<RoomCapabilityId, RoomCapabilityKey<*>> =
        StandardRoomCapabilityContracts.bindings as java.util.Map<RoomCapabilityId, RoomCapabilityKey<*>>
}
