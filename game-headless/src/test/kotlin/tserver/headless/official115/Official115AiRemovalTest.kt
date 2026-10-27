package tserver.headless.official115

import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import tserver.game.*

class Official115AiRemovalTest {
    private val removal = Official115AiRemoval(AiRemovalNetwork::class.java, AiRemovalPlayer::class.java,
        AiRemovalConnection::class.java, AiRemovalAi::class.java)
    private lateinit var net: AiRemovalNetwork
    private lateinit var host: AiRemovalConnection
    private lateinit var ai: AiRemovalAi

    @BeforeEach
    fun setup() {
        AiRemovalPlayer.slots.fill(null)
        net = AiRemovalNetwork()
        host = AiRemovalConnection(AiRemovalPlayer(0))
        net.aM += host
        ai = AiRemovalAi(1)
    }

    private fun record(player: AiRemovalPlayer = ai) =
        Official115Connection(player, player, player.k, true, false, ai = true)
    private fun apply(target: Official115Connection = record(), actor: Any? = host) =
        removal.apply(net, target, actor, host)

    @Test
    fun `official removal clears only the selected ai and broadcasts the current roster`() {
        val other = AiRemovalAi(2)
        assertEquals(OperationResult.Accepted, apply())
        assertNull(AiRemovalPlayer.k(1))
        assertSame(host.z, AiRemovalPlayer.k(0))
        assertSame(other, AiRemovalPlayer.k(2))
        assertEquals(listOf("f:1", "Q:0,2"), net.events)
        assertEquals(OperationResult.Rejected(RejectReason.INVALID_ARGUMENT), apply())
        assertEquals(2, net.events.size)
    }

    @Test
    fun `actual ai subclass and slot identity are required even for the console`() {
        val human = record(host.z)
        assertEquals(OperationResult.Rejected(RejectReason.INVALID_ARGUMENT), apply(human, null))
        val stale = record()
        val replacement = AiRemovalAi(1)
        assertEquals(OperationResult.Rejected(RejectReason.INVALID_ARGUMENT), apply(stale))
        assertSame(replacement, AiRemovalPlayer.k(1))
        assertTrue(net.events.isEmpty())
        assertEquals(OperationResult.Accepted, apply(record(replacement), null))
    }

    @Test
    fun `only the current connected controller may remove ai`() {
        val guest = AiRemovalConnection(AiRemovalPlayer(2))
        net.aM += guest
        assertEquals(OperationResult.Rejected(RejectReason.NOT_AUTHORIZED), apply(actor = guest))
        host.p = false
        assertEquals(OperationResult.Rejected(RejectReason.NOT_AUTHORIZED), apply())
        host.p = true
        host.a = true
        assertEquals(OperationResult.Rejected(RejectReason.NOT_AUTHORIZED), apply())
        host.a = false
        net.aM.remove(host)
        assertEquals(OperationResult.Rejected(RejectReason.NOT_AUTHORIZED), apply())
        assertTrue(net.events.isEmpty())
        assertSame(ai, AiRemovalPlayer.k(1))
    }

    @Test
    fun `starting and started games and nonservers cannot remove ai`() {
        net.starting = true
        assertEquals(OperationResult.Rejected(RejectReason.INVALID_STATE), apply())
        net.starting = false
        net.aW = true
        assertEquals(OperationResult.Rejected(RejectReason.INVALID_STATE), apply())
        net.aW = false
        net.C = false
        assertEquals(OperationResult.Rejected(RejectReason.INVALID_STATE), apply())
        assertTrue(net.events.isEmpty())
    }

    @Test
    fun `official executor that leaves the slot occupied is not reported successful`() {
        net.ignoreRemoval = true
        assertEquals(OperationResult.Rejected(RejectReason.INVALID_STATE), apply())
        assertEquals(listOf("f:1"), net.events)
        assertSame(ai, AiRemovalPlayer.k(1))
    }
}

open class AiRemovalPlayer(@JvmField var k: Int) {
    init { slots[k] = this }
    companion object {
        val slots = arrayOfNulls<AiRemovalPlayer>(4)
        @JvmStatic fun k(index: Int) = slots.getOrNull(index)
    }
}
class AiRemovalAi(slot: Int) : AiRemovalPlayer(slot)
class AiRemovalConnection(@JvmField var z: AiRemovalPlayer) {
    @JvmField var p = true
    @JvmField var a = false
}
class AiRemovalNetwork {
    @JvmField val bC = Any()
    @JvmField var C = true
    @JvmField var aW = false
    @JvmField val aM = mutableListOf<AiRemovalConnection>()
    var starting = false
    var ignoreRemoval = false
    val events = mutableListOf<String>()
    fun o() = starting
    fun f(player: AiRemovalPlayer) {
        check(Thread.holdsLock(bC))
        check(player is AiRemovalAi)
        events += "f:${player.k}"
        if (!ignoreRemoval) AiRemovalPlayer.slots[player.k] = null
    }
    fun Q() {
        check(!Thread.holdsLock(bC))
        events += "Q:" + AiRemovalPlayer.slots.filterNotNull().joinToString(",") { it.k.toString() }
    }
}
