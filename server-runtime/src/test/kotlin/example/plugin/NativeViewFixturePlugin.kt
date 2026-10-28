package example.plugin

import tserver.api.Plugin
import tserver.api.PluginContext
import tserver.api.io.CallbackTargetResult
import tserver.api.schedule.ScheduleSubmission

/** 作为独立插件 JAR 测试 API v3 的真实类加载边界。 */
class NativeViewFixturePlugin : Plugin {
    override fun onEnable(context: PluginContext) {
        context.roomView.subscribe { System.setProperty("tserver.test.view", it.scope.sessionId) }
        val target = (context.io.targets.currentRoom() as CallbackTargetResult.Captured).target
        check(context.scheduler.after(target, 0) { System.setProperty("tserver.test.timer", "fired") } is ScheduleSubmission.Accepted)
    }
}
