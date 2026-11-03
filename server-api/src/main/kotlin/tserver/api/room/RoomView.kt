package tserver.api.room

import tserver.api.MessageScope
import tserver.api.MessageTarget
import tserver.api.Registration
import tserver.api.match.MatchRef
import java.util.Collections

data class ConnectionView(
    val playerId: String,
    /** 名册中的连接存在，但本轮没有可用发信引用时为空。 */
    val target: MessageTarget?,
    val name: String?,
    val slot: Int,
    val team: Int?,
    val controller: Boolean,
    val remoteHuman: Boolean,
    val ai: Boolean?,
    val spectator: Boolean?,
    val participantId: String?,
)

/** 参赛事实不是消息目标；连接不可用时 connectionAtStart 为空。 */
data class MatchRosterEntry(
    val participantId: String,
    val nameAtStart: String?,
    val slotAtStart: Int,
    val teamAtStart: Int?,
    val remoteHuman: Boolean,
    val ai: Boolean?,
    val spectator: Boolean?,
    val connectionAtStart: MessageTarget?,
)

enum class RosterState { COLLECTING, READY, INCOMPLETE, CONFLICT }
enum class RosterProblem { START_ROSTER_UNCONFIRMED, INVALID_PARTICIPANT, DUPLICATE_PARTICIPANT, ROSTER_CHANGED }

class MatchRoster(
    val match: MatchRef,
    val state: RosterState,
    val revision: Long,
    entries: List<MatchRosterEntry>,
    problems: List<RosterProblem>,
) {
    val entries: List<MatchRosterEntry> = Collections.unmodifiableList(ArrayList(entries))
    val problems: List<RosterProblem> = Collections.unmodifiableList(ArrayList(problems))
}

class RoomViewSnapshot(
    val scope: MessageScope,
    val revision: Long,
    val sampledTick: Long?,
    connections: List<ConnectionView>,
    val currentMatch: MatchRef?,
    val roster: MatchRoster?,
    /** null 表示当前后端未采样；不能把缺失字段解释为未锁定。 */
    val teamsLocked: Boolean? = null,
) {
    /** API 6 二进制入口；新增事实只能通过后续构造器提供。 */
    constructor(
        scope: MessageScope,
        revision: Long,
        sampledTick: Long?,
        connections: List<ConnectionView>,
        currentMatch: MatchRef?,
        roster: MatchRoster?,
    ) : this(scope, revision, sampledTick, connections, currentMatch, roster, null)

    val connections: List<ConnectionView> = Collections.unmodifiableList(ArrayList(connections))
}

enum class RoomViewFailure { UNSUPPORTED, WRONG_THREAD, OWNER_CLOSED, UNAVAILABLE }
sealed interface RoomViewResult {
    data class Available(val snapshot: RoomViewSnapshot) : RoomViewResult
    data class Rejected(val reason: RoomViewFailure) : RoomViewResult
}

fun interface RoomViewListener { fun onChange(snapshot: RoomViewSnapshot) }

/** 宿主线程读取已经发布的快照；订阅不回放，使用者可在订阅后读取当前值。 */
interface PluginRoomView {
    fun snapshot(): RoomViewResult
    fun subscribe(listener: RoomViewListener): Registration

    object Unsupported : PluginRoomView {
        override fun snapshot() = RoomViewResult.Rejected(RoomViewFailure.UNSUPPORTED)
        override fun subscribe(listener: RoomViewListener): Registration =
            throw tserver.api.UnsupportedCapabilityException(tserver.api.HostCapability.ROOM_VIEW)
    }
}
