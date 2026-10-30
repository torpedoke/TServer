package tserver.runtime.application

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test
import tserver.api.AutomationPlayer
import tserver.api.RoomLifecycleAction
import tserver.api.RoomLifecycleModeContext
import tserver.api.RoomLifecycleModeDefinition
import tserver.api.RoomLifecycleModeHandler
import tserver.api.RoomLifecycleTrigger

class RoomLifecycleModeRegistryTest {
    private val context = RoomLifecycleModeContext(
        trigger = RoomLifecycleTrigger.MATCH_RESULT,
        generation = 3,
        players = listOf(AutomationPlayer("player", 0, true, true, false, false)),
    )

    @Test
    fun `built in lifecycle modes are always available`() {
        val registry = RoomLifecycleModeRegistry()
        assertEquals(
            RoomLifecycleModeResolution.Action(RoomLifecycleAction.RETURN_TO_LOBBY),
            registry.resolve(RoomLifecycleModeRegistry.RETURN_TO_LOBBY, context),
        )
        assertEquals(
            RoomLifecycleModeResolution.Action(RoomLifecycleAction.CLOSE_ROOM),
            registry.resolve(RoomLifecycleModeRegistry.CLOSE_ROOM, context),
        )
        assertEquals(
            RoomLifecycleModeResolution.Action(RoomLifecycleAction.RESTART_ROOM),
            registry.resolve(RoomLifecycleModeRegistry.RESTART_ROOM, context),
        )
        assertEquals(
            RoomLifecycleModeResolution.Action(RoomLifecycleAction.OPEN_ROOM),
            registry.resolve(RoomLifecycleModeRegistry.OPEN_ROOM, context),
        )
    }

    @Test
    fun `plugin modes are namespaced and disappear with their registration`() {
        val registry = RoomLifecycleModeRegistry()
        var observed: RoomLifecycleModeContext? = null
        val registration = registry.register("example", { true }, RoomLifecycleModeDefinition(
            "by-round",
            "根据对局事实决定",
            RoomLifecycleModeHandler {
                observed = it
                RoomLifecycleAction.RESTART_ROOM
            },
        ))

        assertEquals(
            RoomLifecycleModeResolution.Action(RoomLifecycleAction.RESTART_ROOM),
            registry.resolve("example:by-round", context),
        )
        assertEquals(context, observed)
        assertThrows(IllegalArgumentException::class.java) {
            registry.register("example", { true }, RoomLifecycleModeDefinition(
                "by-round", "重复", RoomLifecycleModeHandler { null },
            ))
        }

        registration.close()
        registration.close()
        assertEquals(
            RoomLifecycleModeResolution.Unavailable("模式未注册或所属插件已停用"),
            registry.resolve("example:by-round", context),
        )
    }

    @Test
    fun `inactive plugin and deferred handler do not select a lifecycle action`() {
        val registry = RoomLifecycleModeRegistry()
        registry.register("inactive", { false }, RoomLifecycleModeDefinition(
            "never", "不会执行", RoomLifecycleModeHandler { RoomLifecycleAction.CLOSE_ROOM },
        ))
        assertEquals(
            RoomLifecycleModeResolution.Unavailable("模式未注册或所属插件已停用"),
            registry.resolve("inactive:never", context),
        )

        registry.register("example", { true }, RoomLifecycleModeDefinition(
            "defer", "等待下一轮", RoomLifecycleModeHandler { null },
        ))
        assertEquals(RoomLifecycleModeResolution.Deferred, registry.resolve("example:defer", context))
    }
}
