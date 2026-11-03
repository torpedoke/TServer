package tserver.headless.official115

import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import tserver.game.*

class Official115LobbyMembersTest {
    private lateinit var net: MemberTestNetwork
    private lateinit var host: MemberTestConnection
    private lateinit var guest: MemberTestConnection
    private val members = Official115LobbyMembers(MemberTestNetwork::class.java,
        MemberTestPlayer::class.java, MemberTestConnection::class.java)

    @BeforeEach
    fun setup() {
        MemberTestPlayer.slots.fill(null)
        net = MemberTestNetwork()
        host = MemberTestConnection(MemberTestPlayer(0, 0))
        guest = MemberTestConnection(MemberTestPlayer(1, 1))
        net.aM += listOf(host, guest)
    }

    private fun record(con: MemberTestConnection = guest) = Official115Connection(con, con.z, con.z.k, true, true)
    private fun apply(target: Official115Connection = record(), actor: Any? = host,
        position: LobbyPosition? = null, team: LobbyTeam? = null) = members.apply(net, target, actor, host, position, team)

    @Test fun pluginMoveRechecksDestinationUnderOfficialMemberLock() {
        val result = members.apply(net, record(), null, host, LobbyPosition.Slot(0), LobbyTeam.Fixed(1), allowSwap = false)
        assertTrue(result is OperationResult.Rejected)
        assertEquals("true", (result as OperationResult.Rejected).detail!!.context[EXECUTION_NOT_STARTED])
        assertEquals(0, net.moves)
        assertSame(host.z, MemberTestPlayer.k(0))
        assertEquals(OperationResult.Accepted, members.apply(net, record(), null, host, LobbyPosition.Slot(2), LobbyTeam.Fixed(1), allowSwap = false))
    }

    @Test
    fun `host swaps occupied slots through official executor and broadcasts final team`() {
        assertEquals(OperationResult.Accepted, apply(position = LobbyPosition.Slot(0), team = LobbyTeam.Auto))
        assertEquals(0, guest.z.k)
        assertEquals(1, host.z.k)
        assertSame(guest.z, MemberTestPlayer.k(0))
        assertEquals(0, guest.z.r)
        assertEquals(1, net.moves)
        assertEquals(listOf(0 to 0, 1 to 1), net.lastBroadcast)
        assertEquals(1, net.broadcasts)
    }

    @Test
    fun `spectator entry exit and lack of spectator capacity are checked before writing`() {
        net.ay.o = false
        assertTrue(apply(position = LobbyPosition.Spectator) is OperationResult.Rejected)
        assertEquals(0, net.moves)
        net.ay.o = true
        assertEquals(OperationResult.Accepted, apply(position = LobbyPosition.Spectator))
        assertTrue(guest.z.b())
        assertTrue(guest.z.k >= MemberTestPlayer.c)
        assertTrue(apply(team = LobbyTeam.Fixed(1)) is OperationResult.Rejected)
        assertEquals(OperationResult.Accepted, apply(position = LobbyPosition.Slot(2)))
        assertEquals(0, guest.z.r)
        MemberTestPlayer(4, -3)
        MemberTestPlayer(5, -3)
        val before = net.moves
        assertTrue(apply(position = LobbyPosition.Spectator) is OperationResult.Rejected)
        assertEquals(before, net.moves)
    }

    @Test
    fun `self management respects team locks fixed teams and occupied human positions`() {
        assertTrue(apply(actor = guest, position = LobbyPosition.Slot(0)) is OperationResult.Rejected)
        net.ay.m = true
        assertTrue(apply(actor = guest, team = LobbyTeam.Fixed(2)) is OperationResult.Rejected)
        // 房主的授权管理不受普通玩家锁队限制；仍受开局与固定队伍规则约束。
        assertEquals(OperationResult.Accepted, apply(team = LobbyTeam.Fixed(2)))
        net.ay.m = false
        net.ay.n = true
        assertTrue(apply(team = LobbyTeam.Fixed(3)) is OperationResult.Rejected)
        assertEquals(OperationResult.Accepted, apply(position = LobbyPosition.Slot(2), team = LobbyTeam.Fixed(3)))
        assertEquals(0, guest.z.r)
    }

    @Test
    fun `stale target disconnected actor invalid ranges and started game never mutate`() {
        val stale = record()
        guest.z.k = 3
        assertTrue(apply(stale, team = LobbyTeam.Auto) is OperationResult.Rejected)
        guest.z.k = 1
        host.a = true
        assertTrue(apply(team = LobbyTeam.Auto) is OperationResult.Rejected)
        host.a = false
        assertTrue(apply(position = LobbyPosition.Slot(-1)) is OperationResult.Rejected)
        assertTrue(apply(position = LobbyPosition.Slot(MemberTestPlayer.c)) is OperationResult.Rejected)
        assertTrue(apply(team = LobbyTeam.Fixed(100)) is OperationResult.Rejected)
        net.starting = true
        assertTrue(apply(team = LobbyTeam.Auto) is OperationResult.Rejected)
        net.starting = false
        net.aW = true
        assertTrue(apply(position = LobbyPosition.Slot(2)) is OperationResult.Rejected)
        assertEquals(0, net.moves)
        assertEquals(0, net.broadcasts)
        assertEquals(1, guest.z.r)
    }

    @Test
    fun `connection replacement cannot receive an old target operation and ai uses official table identity`() {
        val stale = record()
        guest.z = MemberTestPlayer(1, 1)
        assertTrue(apply(stale, team = LobbyTeam.Fixed(2)) is OperationResult.Rejected)
        val ai = MemberTestPlayer(2, 0).apply { w = true }
        val aiRecord = Official115Connection(ai, ai, 2, true, false, ai = true)
        assertEquals(OperationResult.Accepted, apply(aiRecord, team = LobbyTeam.Fixed(2)))
        assertEquals(2, ai.r)
        assertTrue(apply(aiRecord, actor = guest, team = LobbyTeam.Auto) is OperationResult.Rejected)
    }

    @Test
    fun `official move with no state change is rejected rather than reported successful`() {
        net.ignoreMoves = true
        assertEquals(OperationResult.Rejected(RejectReason.INVALID_STATE), apply(position = LobbyPosition.Slot(3)))
        assertEquals(1, guest.z.k)
        assertEquals(1, guest.z.r)
        assertEquals(0, net.broadcasts)
    }
}

// 反射契约替身：只模拟用于门禁测试的官方接口。真实方法签名另用官方 JAR 核验。
class MemberTestSettings { @JvmField var m = false; @JvmField var n = false; @JvmField var o = true }
class MemberTestConnection(@JvmField var z: MemberTestPlayer) { @JvmField var p = true; @JvmField var a = false }
class MemberTestPlayer(@JvmField var k: Int, @JvmField var r: Int) {
    @JvmField var w = false
    init { slots[k] = this }
    fun b() = r == -3
    companion object {
        @JvmField val c = 4
        val slots = arrayOfNulls<MemberTestPlayer>(6)
        @JvmStatic fun k(index: Int) = slots.getOrNull(index)
        @JvmStatic fun H() = (c until slots.size).firstOrNull { slots[it] == null } ?: -1
    }
}
class MemberTestNetwork {
    @JvmField val bC = Any()
    @JvmField var C = true
    @JvmField var aW = false
    @JvmField val ay = MemberTestSettings()
    @JvmField val aM = mutableListOf<MemberTestConnection>()
    var starting = false
    var moves = 0
    var ignoreMoves = false
    var broadcasts = 0
    var lastBroadcast = emptyList<Pair<Int, Int>>()
    fun o() = starting
    fun a(player: MemberTestPlayer, destination: Int) {
        check(Thread.holdsLock(bC))
        moves++
        if (ignoreMoves) return
        val old = player.k
        val target = if (destination == -3) MemberTestPlayer.H() else destination
        val other = MemberTestPlayer.k(target)
        MemberTestPlayer.slots[old] = other
        other?.k = old
        if (other != null && !other.b()) other.r = player.r
        MemberTestPlayer.slots[target] = player
        player.k = target
        if (destination == -3) player.r = -3
    }
    fun M() { check(Thread.holdsLock(bC)) }
    fun Q() {
        check(!Thread.holdsLock(bC))
        broadcasts++
        lastBroadcast = MemberTestPlayer.slots.filterNotNull().map { it.k to it.r }
    }
}
