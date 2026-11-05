package example.plugin

class SchedulerCloseFixturePlugin : tserver.api.Plugin {
    override fun onEnable(context: tserver.api.PluginContext) {
        val properties = System.getProperties()
        val key = "tserver.test.scheduler-close."
        @Suppress("UNCHECKED_CAST")
        val loader = properties[key + "loader"] as java.util.concurrent.atomic.AtomicReference<java.net.URLClassLoader?>
        loader.set(javaClass.classLoader as java.net.URLClassLoader)
        @Suppress("UNCHECKED_CAST")
        val timer = properties[key + "timer"] as java.util.concurrent.atomic.AtomicReference<tserver.api.schedule.ScheduledTicket?>
        val target = (context.io.targets.currentRoom() as tserver.api.io.CallbackTargetResult.Captured).target
        val accepted = context.scheduler.after(target, 0) {
            properties[key + "entries"] = (properties[key + "entries"] as? Int ?: 0) + 1
            try {
                (properties[key + "close"] as Runnable).run()
                val alive = javaClass.classLoader.getResourceAsStream("scheduler-close-probe.txt")?.use {
                    it.readAllBytes().toString(Charsets.UTF_8) == "alive"
                } == true
                properties[key + "alive"] = alive.toString()
            } catch (error: Throwable) { properties[key + "failure"] = error }
            finally { properties[key + "returned"] = "true" }
        } as tserver.api.schedule.ScheduleSubmission.Accepted
        timer.set(accepted.ticket)
    }

    override fun onDisable() {
        val properties = System.getProperties()
        val key = "tserver.test.scheduler-close.disabled"
        properties[key] = (properties[key] as? Int ?: 0) + 1
    }
}
