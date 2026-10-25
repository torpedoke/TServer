package tserver.headless.official115

import tserver.game.PlayerMatchState
import java.lang.reflect.Field
import java.lang.reflect.Method
import java.lang.reflect.Modifier

/** Official PC 1.15 player outcome mapping, resolved once and read only on the game thread. */
internal class Official115MatchOutcomes(private val playerType: Class<*>) {
    private companion object {
        const val PLAYER_LIST_ALL = "b"
        const val PLAYER_SURRENDERED = "E"
        const val PLAYER_VICTORY = "H"
        const val PLAYER_DEFEATED_TECH = "F"
        const val PLAYER_WIPED_OUT = "G"
        const val PLAYER_SHARED_CONTROL_MANUAL = "I"
        const val PLAYER_SHARED_CONTROL_AUTOMATIC = "J"
    }

    private val listAllPlayers: Method = playerType.getMethod(PLAYER_LIST_ALL, Boolean::class.javaPrimitiveType).also {
        require(Modifier.isStatic(it.modifiers) && List::class.java.isAssignableFrom(it.returnType)) {
            "官方玩家列表入口签名不匹配：$it"
        }
    }
    // p() 返回 I || J，是共享控制判断，不能用来判败。
    private val surrendered: Field = booleanField(PLAYER_SURRENDERED)
    private val victory: Field = booleanField(PLAYER_VICTORY)
    private val defeatedByTech: Field = booleanField(PLAYER_DEFEATED_TECH)
    private val wipedOut: Field = booleanField(PLAYER_WIPED_OUT)
    private val sharedControlManual: Field = booleanField(PLAYER_SHARED_CONTROL_MANUAL)
    private val sharedControlAutomatic: Field = booleanField(PLAYER_SHARED_CONTROL_AUTOMATIC)

    fun players(): List<Any> {
        val listed = listAllPlayers.invoke(null, true) as? Iterable<*>
            ?: error("官方全玩家列表没有返回可遍历集合")
        return listed.filterNotNull().filter(playerType::isInstance).map { it }
    }

    fun read(player: Any, sampledTick: Long? = null): PlayerMatchState {
        require(playerType.isInstance(player)) { "玩家对象不是当前官方 Player 类型" }
        return PlayerMatchState(
            victory = victory.getBoolean(player),
            defeatedByTech = defeatedByTech.getBoolean(player),
            wipedOut = wipedOut.getBoolean(player),
            surrendered = surrendered.getBoolean(player),
            sharedControlManual = sharedControlManual.getBoolean(player),
            sharedControlAutomatic = sharedControlAutomatic.getBoolean(player),
            sampledTick = sampledTick,
        )
    }

    private fun booleanField(name: String): Field = playerType.getField(name).also {
        require(it.type == Boolean::class.javaPrimitiveType && !Modifier.isStatic(it.modifiers)) {
            "官方玩家状态字段签名不匹配：$it"
        }
    }
}
