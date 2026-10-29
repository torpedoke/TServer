package tserver.runtime.room

import tserver.room.*
import tserver.runtime.application.HostedRoom

sealed interface EntryEvent {
    data class Connected(val arrival: EntryArrival) : EntryEvent
    data class Answered(val answer: EntryAnswer) : EntryEvent
    data class Disconnected(val connection: ConnectionRef) : EntryEvent
    data class StartRequested(val connection: ConnectionRef) : EntryEvent
}

/**
 * 入口后端负责协议和真实资源；没有 GameSession。即使复用官方引擎，也必须从开放监听前
 * 禁止所有开局路径，不能只依赖按钮隐藏或本层收到 StartRequested 后才拒绝。
 */
interface EntryBackend : HostedRoom {
    val connections: ConnectionTransport
    val supportedModes: Set<EntryMode>
    fun capacity(): RoomCapacity
    /** 有界非阻塞取走，最多 limit 个输入；回调不得直接执行 EntryFlow。 */
    fun drainEvents(limit: Int): List<EntryEvent>
    fun denyStart(connection: ConnectionRef)
}

/** 入口角色 + 入口流程 + 协议后端。mode/backend 只在组装时选择，事件处理不做后端类型分支。 */
class EntryRoom(
    override val ref: RoomRef,
    override val spec: EntryRoomSpec,
    private val backend: EntryBackend,
    private val flow: EntryFlow,
    private val endpoint: RedirectEndpoint? = null,
) : ManagedRoom, HostedRoom by backend {
    private val thread = RoomThread()
    override val connections: ConnectionTransport get() = backend.connections

    init {
        require(flow.mode == spec.mode) { "Entry flow mode differs from room specification" }
        require(spec.mode in backend.supportedModes) { "Entry backend does not support this mode" }
        val required = flow.requiredCapabilities + RoomCapability.REDIRECT +
            if (spec.mode == EntryMode.LOBBY) setOf(RoomCapability.BATTLEROOM) else emptySet()
        require(backend.connections.capabilities.containsAll(required)) { "Entry backend lacks required capabilities" }
    }

    override fun describe(lifecycle: RoomLifecycle): RoomDescriptor = RoomDescriptor(
        ref, spec, lifecycle, null, AdmissionMode.OPEN, backend.capacity(), endpoint,
        backend.connections.capabilities - RoomCapability.AUTHORITATIVE_GAME,
    )

    override fun step() {
        thread.check()
        val events = backend.drainEvents(32)
        check(events.size <= 32) { "Entry backend exceeded its input budget" }
        events.forEach { event ->
            when (event) {
                is EntryEvent.Connected -> if (valid(event.arrival.connection)) flow.connected(event.arrival)
                is EntryEvent.Answered -> if (valid(event.answer.connection)) flow.answered(event.answer)
                is EntryEvent.Disconnected -> if (event.connection.room == ref) flow.disconnected(event.connection)
                is EntryEvent.StartRequested -> if (valid(event.connection)) backend.denyStart(event.connection)
            }
        }
        flow.step()
    }

    private fun valid(connection: ConnectionRef): Boolean = connection.room == ref &&
        backend.connections.connection(connection)?.let { it.ref == connection && it.role == RoomRole.ENTRY } == true
}
