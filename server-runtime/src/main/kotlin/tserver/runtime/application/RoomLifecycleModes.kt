package tserver.runtime.application

import tserver.api.Registration
import tserver.api.RoomLifecycleAction
import tserver.api.RoomLifecycleModeContext
import tserver.api.RoomLifecycleModeDefinition
import tserver.runtime.plugin.rethrowFatalPluginError
import java.util.logging.Level
import java.util.logging.Logger

sealed interface RoomLifecycleModeResolution {
    data class Action(val action: RoomLifecycleAction) : RoomLifecycleModeResolution
    data object Deferred : RoomLifecycleModeResolution
    data class Unavailable(val detail: String) : RoomLifecycleModeResolution
}

/**
 * 内置模式始终存在；插件模式按 `<plugin-id>:<name>` 注册，并随插件租约撤销。
 * 插件回调在本注册表锁外执行，避免插件代码阻塞其他生命周期操作。
 */
class RoomLifecycleModeRegistry {
    private data class Entry(
        val owner: String,
        val definition: RoomLifecycleModeDefinition,
        val active: () -> Boolean,
    )

    private val entries = LinkedHashMap<String, Entry>()

    @Synchronized
    fun register(
        owner: String,
        active: () -> Boolean,
        definition: RoomLifecycleModeDefinition,
    ): Registration {
        require(owner.matches(PLUGIN_ID)) { "插件 ID 无效：$owner" }
        require(definition.name.matches(MODE_NAME)) { "生命周期模式名无效：${definition.name}" }
        require(definition.description.isNotBlank()) { "生命周期模式说明不能为空" }
        val modeId = "$owner:${definition.name}"
        check(modeId !in BUILT_INS) { "不能覆盖内置生命周期模式：$modeId" }
        require(modeId !in entries) { "生命周期模式已注册：$modeId" }
        val entry = Entry(owner, definition, active)
        entries[modeId] = entry
        var closed = false
        return Registration {
            synchronized(this) {
                if (!closed && entries[modeId] === entry) entries.remove(modeId)
                closed = true
            }
        }
    }

    fun resolve(modeId: String, context: RoomLifecycleModeContext): RoomLifecycleModeResolution {
        BUILT_INS[modeId]?.let { return RoomLifecycleModeResolution.Action(it) }
        val entry = synchronized(this) {
            entries[modeId]?.takeIf {
                try {
                    it.active()
                } catch (error: Throwable) {
                    rethrowFatalPluginError(error)
                    false
                }
            }
        } ?: return RoomLifecycleModeResolution.Unavailable("模式未注册或所属插件已停用")
        return try {
            entry.definition.handler.decide(context)?.let(RoomLifecycleModeResolution::Action)
                ?: RoomLifecycleModeResolution.Deferred
        } catch (error: Throwable) {
            rethrowFatalPluginError(error)
            LOG.log(Level.WARNING, "生命周期模式执行失败：${entry.owner}:${entry.definition.name}", error)
            RoomLifecycleModeResolution.Unavailable("插件模式执行失败")
        }
    }

    companion object {
        const val RETURN_TO_LOBBY = "return_to_lobby"
        const val CLOSE_ROOM = "close_room"
        const val RESTART_ROOM = "restart_room"
        const val OPEN_ROOM = "open_room"

        val builtInIds: Set<String> = setOf(RETURN_TO_LOBBY, CLOSE_ROOM, RESTART_ROOM, OPEN_ROOM)

        private val PLUGIN_ID = Regex("[a-z][a-z0-9_-]{0,63}")
        private val MODE_NAME = Regex("[a-z][a-z0-9_-]{0,63}")
        private val BUILT_INS = mapOf(
            RETURN_TO_LOBBY to RoomLifecycleAction.RETURN_TO_LOBBY,
            CLOSE_ROOM to RoomLifecycleAction.CLOSE_ROOM,
            RESTART_ROOM to RoomLifecycleAction.RESTART_ROOM,
            OPEN_ROOM to RoomLifecycleAction.OPEN_ROOM,
        )
        private val LOG = Logger.getLogger(RoomLifecycleModeRegistry::class.java.name)
    }
}
