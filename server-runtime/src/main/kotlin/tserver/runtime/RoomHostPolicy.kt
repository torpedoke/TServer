package tserver.runtime

import tserver.game.MatchSnapshot
import tserver.game.PlayerId

/** 只决定人选；授予协议权限由 GameSession 通过契约执行。 */
fun interface RoomHostPolicy {
    fun select(snapshot: MatchSnapshot): PlayerId?
}

/** 默认策略：最早进入且仍在线的真人；离开后顺延，空房返回 null。 */
object FirstPlayerHostPolicy : RoomHostPolicy {
    override fun select(snapshot: MatchSnapshot): PlayerId? = snapshot.players
        .asSequence()
        .filter { it.generation == snapshot.generation && it.connected && it.remoteHuman }
        .minByOrNull { it.joinSequence }
        ?.id
}
