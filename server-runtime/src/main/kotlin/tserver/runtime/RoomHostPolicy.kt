package tserver.runtime

import tserver.game.MatchSnapshot
import tserver.game.PlayerId

/** 只决定人选；授予协议权限由 GameSession 通过契约执行。 */
fun interface RoomHostPolicy {
    fun select(snapshot: MatchSnapshot): PlayerId?
}

/** 内置选主规则。指定 UID 的身份来源尚未定义，不能用连接 PlayerId 冒充。 */
enum class RoomHostPolicyMode {
    NONE,
    FIRST_PLAYER,
    SPECIFIED_UID;

    fun createPolicy(): RoomHostPolicy = when (this) {
        NONE -> NoPlayerHostPolicy
        FIRST_PLAYER -> FirstPlayerHostPolicy
        // TODO: 确定持久 UID 来源及身份验证后实现指定玩家规则。
        SPECIFIED_UID -> throw IllegalArgumentException("指定玩家 UID 房主规则尚未实现（TODO）")
    }
}

/** 无玩家房主；控制台和应用管理入口仍可管理房间。 */
object NoPlayerHostPolicy : RoomHostPolicy {
    override fun select(snapshot: MatchSnapshot): PlayerId? = null
}

/** 默认策略：最早进入且仍在线的真人；离开后顺延，空房返回 null。 */
object FirstPlayerHostPolicy : RoomHostPolicy {
    override fun select(snapshot: MatchSnapshot): PlayerId? = snapshot.players
        .asSequence()
        .filter { it.generation == snapshot.generation && it.connected && it.remoteHuman }
        .minByOrNull { it.joinSequence }
        ?.id
}
