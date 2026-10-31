package tserver.runtime.room

import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import tserver.room.*
import java.time.Duration

class RoomStateStoreTest {
    @Test fun `duplicate and old samples cannot refresh or replace instance state`() {
        var now = 0L
        val ref = roomRef("target")
        val spec = GameRoomSpec(RoomSpecId("game"), testCompatibility)
        val descriptor = RoomDescriptor(ref, spec, RoomLifecycle.READY, GamePhase.LOBBY, AdmissionMode.OPEN,
            RoomCapacity(2, 0, 0), testEndpoint, setOf(RoomCapability.AUTHORITATIVE_GAME))
        val store = RoomStateStore(ref, spec.id, RoomRole.GAME) { now }
        store.process(RoomProcessState.ALIVE)
        assertEquals(RoomSampleQuality.NEVER_SAMPLED, store.snapshot().quality)
        assertNull(store.snapshot().descriptor)
        assertTrue(store.sample(1, descriptor, Duration.ofSeconds(5)))
        now = Duration.ofSeconds(4).toNanos()
        assertFalse(store.sample(1, descriptor, Duration.ofSeconds(5)))
        now = Duration.ofSeconds(5).toNanos()
        assertEquals(RoomSampleQuality.STALE, store.snapshot().quality)
        assertFalse(store.snapshot().schedulable)
        assertFalse(store.sample(0, descriptor, Duration.ofSeconds(5)))
        val old = RoomDescriptor(roomRef("other"), spec, RoomLifecycle.READY, GamePhase.LOBBY,
            AdmissionMode.OPEN, RoomCapacity(2, 0, 0), testEndpoint, emptySet())
        assertFalse(store.sample(2, old, Duration.ofSeconds(5)))
        assertTrue(store.sample(2, descriptor, Duration.ofSeconds(5)))
        assertTrue(store.snapshot().schedulable)
        store.failed("SNAPSHOT_FAILED")
        assertEquals(RoomSampleQuality.FAILED, store.snapshot().quality)
        assertFalse(store.sample(2, descriptor, Duration.ofSeconds(5)))
        assertEquals(RoomSampleQuality.FAILED, store.snapshot().quality)
        assertTrue(store.sample(3, descriptor, Duration.ofSeconds(2), Duration.ofSeconds(3)))
        assertEquals(RoomSampleQuality.FRESH, store.snapshot().quality)
        assertEquals(3000L, store.snapshot().sampleAgeMillis)
        now += Duration.ofSeconds(2).toNanos()
        assertEquals(RoomSampleQuality.STALE, store.snapshot().quality)
        assertEquals(5000L, store.snapshot().sampleAgeMillis)
    }
}
